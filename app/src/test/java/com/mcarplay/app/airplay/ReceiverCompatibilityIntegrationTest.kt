package com.mcarplay.app.airplay

import android.app.Service
import android.content.Intent
import com.mcarplay.app.SessionController
import com.mcarplay.app.SessionHandoffOwnership
import com.mcarplay.app.audio.AudioCodec
import com.mcarplay.app.compat.CompatibilityPrefs
import com.mcarplay.app.compat.CompatibilityStage
import com.mcarplay.app.compat.PolicyFreezeBoundary
import com.mcarplay.app.compat.ReceiverCompatibility
import com.mcarplay.app.compat.ReceiverObservation
import com.mcarplay.app.compat.VehiclePreset
import com.mcarplay.app.compat.VehiclePresetRuntime
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.net.AirPlayFeatures
import com.mcarplay.app.service.CarPlayService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class ReceiverCompatibilityIntegrationTest {
    @Test
    fun bmwMgu44ClaimsTheInitialScreenOnlyWhenTheVideoPipelineIsReady() {
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            val signals = ReceiverProfile.Signals(model = "MGU-44", manufacturer = "BMW Group")
            val client = AirPlayClient(endpoint().copy(airPlayPort = peer.port, receiverSignals = signals), log = {})
            peer.reply = { request ->
                when (request.path) {
                    "/setup" -> request.respond(200, BinaryPlist.encode(mapOf("eventPort" to 0L, "timingPort" to 0L)))
                    "/info" ->
                        request.respond(
                            200,
                            BinaryPlist.encode(
                                mapOf(
                                    "displays" to listOf(mapOf("uuid" to "display-test")),
                                    "modes" to
                                        mapOf(
                                            "resources" to
                                                listOf(
                                                    modeResource(
                                                        ModeArbiter.SCREEN,
                                                        ModeArbiter.TRANSFER_TAKE,
                                                        ModeArbiter.PRIORITY_USER_INITIATED,
                                                        ModeArbiter.CONSTRAINT_USER_INITIATED,
                                                    ),
                                                ),
                                        ),
                                ),
                            ),
                        )

                    else -> request.respond(200)
                }
            }
            try {
                assertTrue(client.reconnect())
                assertNotNull(client.runSetup())
                assertFalse(client.modes.phoneOwnsScreen)
                assertTrue(client.receiverCompatibility().claimScreenWhenVideoReady)
                assertTrue(client.claimInitialScreenWhenVideoReady())
                assertTrue(client.modes.phoneOwnsScreen)

                assertEquals("SETUP", peer.next()!!.method)
                assertEquals("/info", peer.next()!!.path)
                val claim = peer.next()!!
                assertEquals("/command", claim.path)
                val body = BinaryPlist.parse(claim.body) as Map<*, *>
                assertEquals("modesChanged", body["type"])
                val resources = ((body["params"] as Map<*, *>)["resources"] as List<*>).map { it as Map<*, *> }
                assertEquals(
                    ModeArbiter.Entity.CONTROLLER.code,
                    resources.first { it["resourceID"] == ModeArbiter.SCREEN }["entity"],
                )
            } finally {
                client.close()
            }
        }

        val other =
            AirPlayClient(
                endpoint().copy(receiverSignals = ReceiverProfile.Signals(model = "iDrive 7", manufacturer = "BMW Group")),
                log = {},
            )
        try {
            assertFalse(other.receiverCompatibility().claimScreenWhenVideoReady)
            assertFalse(other.claimInitialScreenWhenVideoReady())
        } finally {
            other.close()
        }
    }

    @Test
    fun setupReadsInitialNightModeFromInfo() {
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            peer.reply = { request ->
                when (request.path) {
                    "/setup" -> request.respond(200, BinaryPlist.encode(mapOf("eventPort" to 0L, "timingPort" to 0L)))
                    "/info" ->
                        request.respond(
                            200,
                            BinaryPlist.encode(
                                mapOf(
                                    "displays" to listOf(mapOf("uuid" to "display-test")),
                                    "nightMode" to true,
                                ),
                            ),
                        )

                    else -> request.respond(200)
                }
            }
            val client =
                AirPlayClient(
                    endpoint().copy(airPlayPort = peer.port, receiverSignals = ReceiverProfile.Signals()),
                    log = {},
                )
            try {
                assertTrue(client.reconnect())
                val setup = client.runSetup()
                assertEquals(true, setup?.nightMode)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun unverifiedEventLinkReceiversAreNotProbedAfterScreenSetup() {
        listOf(
            "unknown" to ReceiverProfile.Signals(model = "Other", manufacturer = "Other", srcvers = "950.7.1"),
            "CarLetter 475.8.2" to
                ReceiverProfile.Signals(
                    name = "Interface TSL_9859",
                    model = "CarPlay",
                    manufacturer = "CarLetter",
                    srcvers = "475.8.2",
                ),
        ).forEach { (name, signals) ->
            AirPlayRecordLifecycleTest.Peer().use { peer ->
                peer.reply = screenSetupReply()
                val logs = mutableListOf<String>()
                val client =
                    AirPlayClient(
                        endpoint().copy(
                            airPlayPort = peer.port,
                            receiverSignals = signals,
                            sourceVersion = signals.srcvers,
                        ),
                        log = logs::add,
                    )
                try {
                    val testCipher = prepareEncryptedConnection(peer)
                    assertTrue(client.reconnect())
                    field("cipher").set(client, testCipher)
                    val recorded = client.record()
                    assertTrue(logs.joinToString("\n"), recorded)
                    assertEquals("RECORD", peer.next()!!.method)
                    assertNotNull(client.runScreenStream(ByteArray(32) { 1 }, "display-test"))
                    assertEquals("SETUP", peer.next()!!.method)
                    assertNull("$name must wait for its own marker", peer.next(300))
                    assertFalse(client.controlIapLinkArmed)
                    assertTrue(logs.any { it.contains("等待车机 marker，不主动发控制通道 detect") })
                } finally {
                    client.close()
                }
            }
        }
    }

    @Test
    fun classicMib3StillGetsTheVerifiedControlChannelProbe() {
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            peer.reply = screenSetupReply()
            val logs = mutableListOf<String>()
            val client =
                AirPlayClient(
                    endpoint().copy(
                        airPlayPort = peer.port,
                        receiverSignals =
                            ReceiverProfile.Signals(
                                model = "AUDI 5163",
                                manufacturer = "DELPHI",
                                sendIds = setOf(0x4301, 0xea03),
                                receiveIds = setOf(0x5703, 0x4e09, 0x4e0b, 0x4e0d, 0x4e0e),
                            ),
                        sourceVersion = "950.7.1",
                    ),
                    log = logs::add,
                    linkGeneration = ReceiverProfile.LinkGeneration.CLASSIC_MIB3,
                )
            try {
                val testCipher = prepareEncryptedConnection(peer)
                assertTrue(client.reconnect())
                field("cipher").set(client, testCipher)
                val recorded = client.record()
                assertTrue(logs.joinToString("\n"), recorded)
                assertEquals("RECORD", peer.next()!!.method)
                assertNotNull(client.runScreenStream(ByteArray(32) { 1 }, "display-test"))
                assertEquals("SETUP", peer.next()!!.method)
                val probe = peer.next()!!
                assertEquals("POST", probe.method)
                assertEquals("/command", probe.path)
                assertTrue(client.controlIapLinkArmed)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun carLetter4758SkipsTheType130TunnelWithoutSendingARequest() {
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            val logs = mutableListOf<String>()
            val client =
                AirPlayClient(
                    endpoint().copy(
                        airPlayPort = peer.port,
                        receiverSignals =
                            ReceiverProfile.Signals(
                                model = "CarPlay",
                                manufacturer = "CarLetter",
                                srcvers = "475.8.2",
                            ),
                        sourceVersion = "475.8.2",
                    ),
                    log = logs::add,
                )
            try {
                assertTrue(client.reconnect())
                assertNull(client.runIapTunnel(ByteArray(32) { 1 }))
                assertNull(peer.next(300))
                assertTrue(logs.any { it.contains("接收端兼容策略跳过 type-130") })
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun gs3ExplicitStartClaimsA500ScreenAndAnnouncesItWithoutTakingAudio() {
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            val previousPreset = VehiclePresetRuntime.current
            VehiclePresetRuntime.current = VehiclePreset.TRUMPCHI_GS3_IAP2_WINDOW
            val intent = ExplicitStartScreenClaim().apply { manualStart() }
            val claim = requireNotNull(intent.lease())
            intent.adopt(claim)
            val logs = mutableListOf<String>()
            val client =
                AirPlayClient(
                    endpoint().copy(
                        airPlayPort = peer.port,
                        receiverSignals = ReceiverProfile.Signals(),
                    ),
                    log = logs::add,
                    explicitStartScreenClaim = claim,
                )
            try {
                peer.reply = { request ->
                    when (request.path) {
                        "/setup" ->
                            request.respond(
                                200,
                                BinaryPlist.encode(mapOf("eventPort" to 0L, "timingPort" to 0L)),
                            )

                        "/info" ->
                            request.respond(
                                200,
                                BinaryPlist.encode(
                                    mapOf(
                                        "displays" to listOf(mapOf("uuid" to "display-test")),
                                        "modes" to
                                            mapOf(
                                                "resources" to
                                                    listOf(
                                                        modeResource(
                                                            ModeArbiter.SCREEN,
                                                            ModeArbiter.TRANSFER_TAKE,
                                                            ModeArbiter.PRIORITY_USER_INITIATED,
                                                            500,
                                                        ),
                                                        modeResource(
                                                            ModeArbiter.MAIN_AUDIO,
                                                            ModeArbiter.TRANSFER_TAKE,
                                                            ModeArbiter.PRIORITY_USER_INITIATED,
                                                            ModeArbiter.CONSTRAINT_NEVER,
                                                        ),
                                                    ),
                                            ),
                                    ),
                                ),
                            )

                        "/command" -> request.respond(200)
                        else -> request.respond(200)
                    }
                }
                assertTrue(client.reconnect())
                val setup = client.runSetup()
                assertNotNull(setup)
                assertTrue(client.modes.phoneOwnsScreen)
                assertFalse("Taking the screen for GS3 must leave main audio with the head unit", client.modes.phoneOwnsAudio)
                assertTrue(logs.any { it.contains("MODE: 用户手动启动且主屏约束≤userInitiated") })
                assertTrue("The intent must survive until modesChanged is acknowledged", claim.isPending())
                assertTrue(client.assertModes(acknowledgeInitialScreenClaim = true))
                assertFalse(claim.isPending())

                assertEquals("SETUP", peer.next()!!.method)
                assertEquals("/info", peer.next()!!.path)
                val modesRequest = peer.next()!!
                assertEquals("/command", modesRequest.path)
                val body = BinaryPlist.parse(modesRequest.body) as Map<*, *>
                assertEquals("modesChanged", body["type"])
                val resources = ((body["params"] as Map<*, *>)["resources"] as List<*>).map { it as Map<*, *> }
                assertEquals(ModeArbiter.Entity.CONTROLLER.code, resources.first { it["resourceID"] == ModeArbiter.SCREEN }["entity"])
                assertEquals(
                    "The initial non-user-initiated modesChanged must not steal main audio",
                    ModeArbiter.Entity.ACCESSORY.code,
                    resources.first { it["resourceID"] == ModeArbiter.MAIN_AUDIO }["entity"],
                )
                assertFalse(claim.consume())
            } finally {
                client.close()
                VehiclePresetRuntime.current = previousPreset
            }
        }
    }

    @Test
    fun gs3ExplicitClaimWaitsWhenInitialAnnouncementNoLongerOwnsTheScreen() {
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            val previousPreset = VehiclePresetRuntime.current
            VehiclePresetRuntime.current = VehiclePreset.TRUMPCHI_GS3_IAP2_WINDOW
            val intent = ExplicitStartScreenClaim().apply { manualStart() }
            val claim = requireNotNull(intent.lease())
            intent.adopt(claim)
            val client =
                AirPlayClient(
                    endpoint().copy(
                        airPlayPort = peer.port,
                        receiverSignals = ReceiverProfile.Signals(),
                    ),
                    log = {},
                    explicitStartScreenClaim = claim,
                )
            try {
                peer.reply = { request ->
                    when (request.path) {
                        "/setup" -> request.respond(200, BinaryPlist.encode(mapOf("eventPort" to 0L)))
                        "/info" ->
                            request.respond(
                                200,
                                BinaryPlist.encode(
                                    mapOf(
                                        "displays" to listOf(mapOf("uuid" to "display-test")),
                                        "modes" to
                                            mapOf(
                                                "resources" to
                                                    listOf(
                                                        modeResource(
                                                            ModeArbiter.SCREEN,
                                                            ModeArbiter.TRANSFER_TAKE,
                                                            ModeArbiter.PRIORITY_USER_INITIATED,
                                                            500,
                                                        ),
                                                    ),
                                            ),
                                    ),
                                ),
                            )

                        else -> request.respond(200)
                    }
                }
                assertTrue(client.reconnect())
                assertNotNull(client.runSetup())
                assertTrue(client.modes.phoneOwnsScreen)

                client.modes.onChangeModes(
                    mapOf(
                        "resources" to
                            listOf(
                                modeResource(
                                    ModeArbiter.SCREEN,
                                    ModeArbiter.TRANSFER_TAKE,
                                    ModeArbiter.PRIORITY_USER_INITIATED,
                                    500,
                                ),
                            ),
                    ),
                )
                assertFalse(client.modes.phoneOwnsScreen)
                assertTrue(client.assertModes(acknowledgeInitialScreenClaim = true))
                assertTrue("A receiver-owned announcement must not consume the retry intent", claim.isPending())

                assertEquals("SETUP", peer.next()!!.method)
                assertEquals("/info", peer.next()!!.path)
                val modesRequest = peer.next()!!
                val body = BinaryPlist.parse(modesRequest.body) as Map<*, *>
                val resources = ((body["params"] as Map<*, *>)["resources"] as List<*>).map { it as Map<*, *> }
                assertEquals(ModeArbiter.Entity.ACCESSORY.code, resources.first { it["resourceID"] == ModeArbiter.SCREEN }["entity"])
            } finally {
                client.close()
                VehiclePresetRuntime.current = previousPreset
            }
        }
    }

    @Test
    fun gs3ExplicitStartLeavesNeverConstraintsAndAutomaticStartsUntouched() {
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            val previousPreset = VehiclePresetRuntime.current
            VehiclePresetRuntime.current = VehiclePreset.TRUMPCHI_GS3_IAP2_WINDOW
            val intent = ExplicitStartScreenClaim().apply { manualStart() }
            val claim = requireNotNull(intent.lease())
            intent.adopt(claim)
            val client =
                AirPlayClient(
                    endpoint().copy(
                        airPlayPort = peer.port,
                        receiverSignals = ReceiverProfile.Signals(),
                    ),
                    log = {},
                    explicitStartScreenClaim = claim,
                )
            try {
                peer.reply = { request ->
                    when (request.path) {
                        "/setup" -> request.respond(200, BinaryPlist.encode(mapOf("eventPort" to 0L)))
                        "/info" ->
                            request.respond(
                                200,
                                BinaryPlist.encode(
                                    mapOf(
                                        "displays" to listOf(mapOf("uuid" to "display-test")),
                                        "modes" to
                                            mapOf(
                                                "resources" to
                                                    listOf(
                                                        modeResource(
                                                            ModeArbiter.SCREEN,
                                                            ModeArbiter.TRANSFER_TAKE,
                                                            ModeArbiter.PRIORITY_USER_INITIATED,
                                                            ModeArbiter.CONSTRAINT_NEVER,
                                                        ),
                                                    ),
                                            ),
                                    ),
                                ),
                            )

                        else -> request.respond(200)
                    }
                }
                assertTrue(client.reconnect())
                assertNotNull(client.runSetup())
                assertFalse("A 1000 constraint must remain with the head unit", client.modes.phoneOwnsScreen)

                val automatic =
                    AirPlayClient(
                        endpoint().copy(
                            airPlayPort = peer.port,
                            receiverSignals = ReceiverProfile.Signals(),
                        ),
                        log = {},
                        explicitStartScreenClaim = ExplicitStartScreenClaim().lease(),
                    )
                try {
                    assertTrue(automatic.reconnect())
                    assertNotNull(automatic.runSetup())
                    assertFalse("An automatic start must not claim the screen", automatic.modes.phoneOwnsScreen)
                } finally {
                    automatic.close()
                }
            } finally {
                client.close()
                VehiclePresetRuntime.current = previousPreset
            }
        }
    }

    @Test
    fun mdnsRefreshRetainsPrivateBindingAndUpdatesCapabilityFingerprint() {
        val observation = ReceiverObservation("local-private-binding", 1, 1)
        val endpoint = endpoint().copy(observation = observation)
        val client = AirPlayClient(endpoint, log = {})
        setInfo(client, listOf(format(102, "media", 1L shl 23)))
        val digest = client.capabilityDigest
        assertTrue(client.updateEndpoint(endpoint.copy(observation = null, advertisedFeatures = 0), "mDNS refresh"))
        assertEquals(observation, client.currentEndpoint.observation)
        assertNotEquals(digest, client.capabilityDigest)
        client.close()
    }

    @Test
    fun negotiatedReceiverIdentityRequiresInfoAndDoesNotNeedPreferences() {
        val client = AirPlayClient(endpoint().copy(sourceVersion = " 365.10.2 "), log = {})
        try {
            assertNull(client.negotiatedReceiverIdentity())
            val generic = mapOf("manufacturer" to "OEM", "model" to "OEM MODEL", "firmwareRevision" to "0.0.1")
            field("negotiatedInfo").set(client, generic)
            assertEquals(ReceiverCompatibility.ReceiverIdentity.GENERIC, client.negotiatedReceiverIdentity())
            field("negotiatedInfo").set(client, generic + ("sourceVersion" to "365.10.3"))
            assertEquals(ReceiverCompatibility.ReceiverIdentity.OTHER, client.negotiatedReceiverIdentity())
        } finally {
            client.close()
        }
    }

    private val signals =
        ReceiverProfile.Signals(
            model = "WinPlay",
            manufacturer = "Roylyl",
            firmwareVersion = "1.2.4",
            externalAccessoryProtocols = setOf("io.github.roylyl.winplay"),
        )

    @Test
    fun frozenPolicyTracksIap2EndpointAndInfoBoundaries() {
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            peer.reply = { request ->
                when (request.path) {
                    "/setup" -> request.respond(200, BinaryPlist.encode(mapOf("eventPort" to 0L, "timingPort" to 0L)))
                    "/info" ->
                        request.respond(
                            200,
                            BinaryPlist.encode(
                                mapOf(
                                    "manufacturer" to "Info maker",
                                    "model" to "Info model",
                                    "features" to AirPlayFeatures.HK_PAIRING_AND_ENCRYPT,
                                    "displays" to listOf(mapOf("uuid" to "display-test")),
                                ),
                            ),
                        )

                    else -> request.respond(200)
                }
            }
            val client =
                AirPlayClient(
                    endpoint().copy(airPlayPort = peer.port, receiverSignals = ReceiverProfile.Signals()),
                    log = {},
                )
            try {
                val identified = client.frozenCompatibilitySnapshot()
                assertEquals(PolicyFreezeBoundary.INITIAL_ENDPOINT, identified.boundary)
                assertEquals(CompatibilityStage.ENDPOINT_DISCOVERY, identified.resolved.stage)
                assertEquals(ReceiverCompatibility.PairingMode.PROBE, identified.policy.pairingMode)

                assertTrue(client.reconnect())
                assertTrue(
                    client.updateEndpoint(
                        client.currentEndpoint.copy(advertisedFeatures = AirPlayFeatures.HK_PAIRING_AND_ENCRYPT),
                        "verified endpoint",
                    ),
                )
                val endpointSnapshot = client.frozenCompatibilitySnapshot()
                assertEquals(PolicyFreezeBoundary.VERIFIED_ENDPOINT_UPDATE, endpointSnapshot.boundary)
                assertEquals(ReceiverCompatibility.PairingMode.PAIR_AND_ENCRYPT, endpointSnapshot.policy.pairingMode)
                assertEquals(
                    "frozen and legacy entries agree after the endpoint boundary",
                    client.receiverCompatibility(),
                    endpointSnapshot.policy,
                )

                assertNotNull(client.runSetup())
                val infoSnapshot = client.frozenCompatibilitySnapshot()
                assertEquals(PolicyFreezeBoundary.AIRPLAY_INFO, infoSnapshot.boundary)
                assertEquals(CompatibilityStage.AIRPLAY_INFO, infoSnapshot.resolved.stage)
                assertEquals("Info maker", infoSnapshot.inputs.signals.manufacturer)
                assertEquals("frozen and legacy entries agree after /info", client.receiverCompatibility(), infoSnapshot.policy)
                assertSame("repeated reads must not recompute the frozen snapshot", infoSnapshot, client.frozenCompatibilitySnapshot())
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun lateEndpointAfterInfoRefreshesFrozenPolicyAtTheEndpointBoundary() {
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            peer.reply = { request ->
                when (request.path) {
                    "/setup" -> request.respond(200, BinaryPlist.encode(mapOf("eventPort" to 0L, "timingPort" to 0L)))
                    "/info" ->
                        request.respond(
                            200,
                            BinaryPlist.encode(
                                mapOf(
                                    "manufacturer" to "Info maker",
                                    "model" to "Info model",
                                    "features" to AirPlayFeatures.HK_PAIRING_AND_ENCRYPT,
                                    "displays" to listOf(mapOf("uuid" to "display-test")),
                                ),
                            ),
                        )

                    else -> request.respond(200)
                }
            }
            val client =
                AirPlayClient(
                    endpoint().copy(airPlayPort = peer.port, receiverSignals = ReceiverProfile.Signals()),
                    log = {},
                )
            try {
                assertTrue(client.reconnect())
                assertNotNull(client.runSetup())
                assertEquals(
                    ReceiverCompatibility.PairingMode.PAIR_AND_ENCRYPT,
                    client.stagedReceiverCompatibility().pairingMode,
                )

                assertTrue(
                    client.updateEndpoint(
                        client.currentEndpoint.copy(advertisedFeatures = 0),
                        "late 0x4301 clears HomeKit pairing",
                    ),
                )
                val late = client.frozenCompatibilitySnapshot()
                assertEquals(PolicyFreezeBoundary.VERIFIED_ENDPOINT_UPDATE, late.boundary)
                assertEquals("the cached /info facts stay on their own boundary", CompatibilityStage.AIRPLAY_INFO, late.resolved.stage)
                assertEquals(ReceiverCompatibility.PairingMode.ADVERTISED_PLAIN, late.policy.pairingMode)
                assertEquals(client.receiverCompatibility(), late.policy)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun manualPresetIsFrozenAndSettingsChangesRefreshFromTheSameProtocolFacts() {
        val previousPreset = VehiclePresetRuntime.current
        try {
            VehiclePresetRuntime.current = VehiclePreset.AUTO
            val client = AirPlayClient(endpoint().copy(receiverSignals = ReceiverProfile.Signals()), log = {})
            try {
                val automatic = client.stagedReceiverCompatibility()
                val automaticSnapshot = client.frozenCompatibilitySnapshot()
                assertFalse(automatic.skipIapTunnel)
                assertEquals(ReceiverCompatibility.PairingMode.PROBE, automatic.pairingMode)

                VehiclePresetRuntime.current = VehiclePreset.CHERY
                val manual = client.stagedReceiverCompatibility()
                val manualSnapshot = client.frozenCompatibilitySnapshot()

                assertTrue("manual preset must be applied on the frozen snapshot", manual.skipIapTunnel)
                assertEquals(32, manual.pinnedMfiChallengeLength)
                assertEquals("legacy entry still agrees after the settings refresh", client.receiverCompatibility(), manual)
                assertEquals(PolicyFreezeBoundary.SETTINGS_CHANGED, manualSnapshot.boundary)
                assertEquals(PolicyFreezeBoundary.INITIAL_ENDPOINT, manualSnapshot.factsBoundary)
                assertEquals(
                    "settings refresh retains the original protocol facts",
                    automaticSnapshot.inputs.signals,
                    manualSnapshot.inputs.signals,
                )
                assertEquals(automaticSnapshot.inputs.facts, manualSnapshot.inputs.facts)
            } finally {
                client.close()
            }
        } finally {
            VehiclePresetRuntime.current = previousPreset
        }
    }

    @Test
    fun lateEndpointFreezeCannotDropInfoPublishedWhileItWaits() {
        val client = AirPlayClient(endpoint().copy(receiverSignals = ReceiverProfile.Signals()), log = {})
        try {
            val info =
                mapOf(
                    "manufacturer" to "Info maker",
                    "model" to "Info model",
                    "features" to AirPlayFeatures.HK_PAIRING_AND_ENCRYPT,
                    "displays" to listOf(mapOf("uuid" to "display-test")),
                )
            val lock = field("policyFreezeLock").get(client)!!
            val workerStarted = CountDownLatch(1)
            val worker =
                Thread(
                    {
                        workerStarted.countDown()
                        client.updateEndpoint(
                            client.currentEndpoint.copy(advertisedFeatures = AirPlayFeatures.HK_PAIRING_AND_ENCRYPT),
                            "late 0x4301",
                        )
                    },
                    "late-endpoint-freeze",
                ).apply { isDaemon = true }
            var blocked = false
            synchronized(lock) {
                worker.start()
                assertTrue("endpoint worker must start", workerStarted.await(2, TimeUnit.SECONDS))
                val deadline = System.currentTimeMillis() + 2_000
                while (worker.state != Thread.State.BLOCKED && System.currentTimeMillis() < deadline) Thread.sleep(1)
                blocked = worker.state == Thread.State.BLOCKED
                // Publish /info while the endpoint freeze waits for the same lock. Before the fix the endpoint freeze
                // had already captured the pre-/info cache and would overwrite the /info snapshot after this block.
                client.publishNegotiatedInfo(info)
            }
            assertTrue("the endpoint freeze must wait for the policy lock", blocked)
            worker.join(5_000)
            assertFalse(worker.isAlive)

            val snapshot = client.frozenCompatibilitySnapshot()
            assertEquals(PolicyFreezeBoundary.VERIFIED_ENDPOINT_UPDATE, snapshot.boundary)
            assertEquals(PolicyFreezeBoundary.VERIFIED_ENDPOINT_UPDATE, snapshot.factsBoundary)
            assertEquals("the /info facts must survive the endpoint boundary", "Info maker", snapshot.inputs.signals.manufacturer)
            assertEquals("Info model", snapshot.inputs.signals.model)
            assertEquals(CompatibilityStage.AIRPLAY_INFO, snapshot.resolved.stage)
            assertEquals(ReceiverCompatibility.PairingMode.PAIR_AND_ENCRYPT, snapshot.policy.pairingMode)
            assertEquals("frozen and legacy entries agree after the interleaving", client.receiverCompatibility(), snapshot.policy)
        } finally {
            client.close()
        }
    }

    @Test
    fun runtimeCompatibilityPrefsRefreshFrozenPolicyBetweenBoundaries() {
        val previousPreset = VehiclePresetRuntime.current
        val previousChery = CompatibilityPrefs.cheryDisableBluetoothRuntime
        val previousTranscode = CompatibilityPrefs.transcodeOnGeometryMismatchRuntime
        try {
            VehiclePresetRuntime.current = VehiclePreset.AUTO
            setCompatibilityRuntime("cheryDisableBluetoothRuntime", false)
            setCompatibilityRuntime("transcodeOnGeometryMismatchRuntime", false)
            val client =
                AirPlayClient(
                    endpoint().copy(
                        receiverSignals = ReceiverProfile.Signals(manufacturer = "CHERY", model = "Tiggo", srcvers = "320.17.7"),
                    ),
                    log = {},
                )
            try {
                val before = client.stagedReceiverCompatibility()
                assertFalse(before.releaseBluetoothAfterSetup)
                assertFalse(before.transcodeOnGeometryMismatch)

                setCompatibilityRuntime("cheryDisableBluetoothRuntime", true)
                setCompatibilityRuntime("transcodeOnGeometryMismatchRuntime", true)
                val after = client.stagedReceiverCompatibility()

                assertTrue("runtime Chery opt-in must re-resolve the frozen snapshot", after.releaseBluetoothAfterSetup)
                assertTrue("runtime transcode switch must re-resolve the frozen snapshot", after.transcodeOnGeometryMismatch)
                assertEquals("frozen and legacy entries agree after runtime pref changes", client.receiverCompatibility(), after)
                val snapshot = client.frozenCompatibilitySnapshot()
                assertEquals(PolicyFreezeBoundary.SETTINGS_CHANGED, snapshot.boundary)
                assertEquals(PolicyFreezeBoundary.INITIAL_ENDPOINT, snapshot.factsBoundary)
            } finally {
                client.close()
            }
        } finally {
            VehiclePresetRuntime.current = previousPreset
            setCompatibilityRuntime("cheryDisableBluetoothRuntime", previousChery)
            setCompatibilityRuntime("transcodeOnGeometryMismatchRuntime", previousTranscode)
        }
    }

    @Test
    fun endpointDeclarationsOverrideBluetoothFeaturesInTheFrozenPolicy() {
        val client =
            AirPlayClient(
                endpoint().copy(
                    receiverSignals =
                        ReceiverProfile.Signals(
                            model = "WinPlay",
                            manufacturer = "Roylyl",
                            firmwareVersion = "1.2.4",
                            features = AirPlayFeatures.MFI_SAP,
                            externalAccessoryProtocols = setOf("io.github.roylyl.winplay"),
                        ),
                ),
                log = {},
            )
        try {
            assertTrue(
                client.updateEndpoint(
                    client.currentEndpoint.copy(advertisedFeatures = AirPlayFeatures.HK_PAIRING_AND_ENCRYPT),
                    "endpoint declares HomeKit",
                ),
            )
            val encrypted = client.frozenCompatibilitySnapshot()
            assertEquals(ReceiverCompatibility.PairingMode.PAIR_AND_ENCRYPT, encrypted.policy.pairingMode)
            assertEquals("WinPlay identity survives the merge", "Roylyl", encrypted.inputs.signals.manufacturer)
            val selectedFeatures = encrypted.inputs.facts.single { it.field == "features" && it.selected }
            assertEquals(
                "endpoint features win over the Bluetooth declaration",
                com.mcarplay.app.compat.CompatibilityFactSource.MDNS,
                selectedFeatures.source,
            )

            assertTrue(client.updateEndpoint(client.currentEndpoint.copy(advertisedFeatures = 0), "endpoint clears HomeKit"))
            assertEquals(ReceiverCompatibility.PairingMode.ADVERTISED_PLAIN, client.stagedReceiverCompatibility().pairingMode)
        } finally {
            client.close()
        }
    }

    @Test
    fun sessionConsumersReadOneFrozenSnapshotUntilTheNextBoundary() {
        val previousPreset = VehiclePresetRuntime.current
        try {
            VehiclePresetRuntime.current = VehiclePreset.MERCEDES_MB_E
            val client =
                AirPlayClient(
                    endpoint().copy(receiverSignals = ReceiverProfile.Signals(model = "MB_E-P-4", manufacturer = "Mercedes-Benz")),
                    log = {},
                )
            try {
                val first = client.stagedReceiverCompatibility()
                val snapshot = client.frozenCompatibilitySnapshot()
                assertTrue(first.rebuildScreenOnResourceReturn)
                repeat(4) {
                    assertEquals("session media rebuild reads the same policy", first, client.stagedReceiverCompatibility())
                    assertSame("no implicit recomputation between boundaries", snapshot, client.frozenCompatibilitySnapshot())
                }
                assertEquals(client.receiverCompatibility(), first)
            } finally {
                client.close()
            }
        } finally {
            VehiclePresetRuntime.current = previousPreset
        }
    }

    @Test
    fun metadataOnlyUpdateChangesPolicyWithoutClosingControlConnection() {
        val endpoint = endpoint()
        val client = AirPlayClient(endpoint, log = {})
        Socket().use { socket ->
            field("socket").set(client, socket)
            assertTrue(client.updateEndpoint(endpoint.copy(advertisedFeatures = 0), "capabilities arrived"))
            assertEquals(ReceiverCompatibility.PairingMode.ADVERTISED_PLAIN, client.receiverCompatibility().pairingMode)
            assertSame(socket, field("socket").get(client))
            assertFalse(socket.isClosed)
            assertTrue(
                client.updateEndpoint(endpoint.copy(advertisedFeatures = AirPlayFeatures.HK_PAIRING_AND_ENCRYPT), "pairing declared"),
            )
            assertEquals(ReceiverCompatibility.PairingMode.PAIR_AND_ENCRYPT, client.receiverCompatibility().pairingMode)
            assertEquals(signals, client.currentEndpoint.receiverSignals)
            val withoutBluetoothFacts = client.currentEndpoint.copy(receiverSignals = ReceiverProfile.Signals(), sourceVersion = "951.1")
            assertTrue(client.updateEndpoint(withoutBluetoothFacts, "mDNS-only refresh"))
            assertEquals(signals, client.currentEndpoint.receiverSignals)
            assertSame(socket, field("socket").get(client))
            client.close()
        }
    }

    @Test
    fun winPlayRejectsPlaceholderIdentityBeforeOpeningSetupResources() {
        val logs = mutableListOf<String>()
        val client = AirPlayClient(endpoint(), log = logs::add)
        try {
            assertNull(client.runSetup())
            assertTrue(logs.any { it.contains("要求真实蓝牙身份") })
            assertFalse(logs.any { it.contains("初始 SETUP body=") })
        } finally {
            client.close()
        }
    }

    @Test
    fun handoffNeedsRecordAndNetworkAuthenticationAndIsClearedOnClose() {
        val client = AirPlayClient(endpoint(), log = {})
        field("recordAccepted").setBoolean(client, true)
        assertFalse(client.networkHandoffReady)
        field("mib3ControlSessionDone").setBoolean(client, true)
        assertFalse("MIB3 资源突发完成不能替代网络认证证据", client.networkHandoffReady)
        field("networkIapAuthenticated").setBoolean(client, true)
        assertTrue(client.networkHandoffReady)
        client.close()
        assertFalse(client.networkHandoffReady)
    }

    @Test
    fun bothBluetoothClosePathsHonorConfirmedNetworkHandoff() {
        val client = AirPlayClient(endpoint(), log = {})
        field("recordAccepted").setBoolean(client, true)
        field("networkIapAuthenticated").setBoolean(client, true)
        val starting =
            SessionController::class.java
                .getDeclaredField("sessionStarting")
                .apply { isAccessible = true }
                .get(SessionController) as AtomicBoolean
        val previousStarting = starting.getAndSet(true)
        val previousClient = SessionController.currentClientForTest()
        val previousCancelled = SessionController.connectCancelledForTest()
        SessionController.setCurrentClientForTest(client)
        SessionController.setConnectCancelledForTest(false)
        try {
            val intent =
                object : Intent() {
                    override fun getAction(): String = CarPlayService.ACTION_AUTO_STOP_SESSION
                }
            assertEquals(Service.START_STICKY, CarPlayService().onStartCommand(intent, 0, 1))
            SessionController.onSenderLinkClosed()
            assertTrue(starting.get())
            assertFalse(SessionController.connectCancelledForTest())
            client.close()
            SessionController.onSenderLinkClosed()
            assertFalse(starting.get())
            assertTrue(SessionController.connectCancelledForTest())
        } finally {
            client.close()
            SessionController.setCurrentClientForTest(previousClient)
            SessionController.setConnectCancelledForTest(previousCancelled)
            starting.set(previousStarting)
        }
    }

    @Test
    fun gs3SetupHandoffKeepsNetworkSessionAcrossBothBluetoothClosePaths() {
        val client = setupClient(endpoint().copy(receiverSignals = ReceiverProfile.Signals()))
        Socket().use { socket ->
            field("socket").set(client, socket)
            setInitialSetupWritten(client, true)
            val starting =
                SessionController::class.java
                    .getDeclaredField("sessionStarting")
                    .apply { isAccessible = true }
                    .get(SessionController) as AtomicBoolean
            val previousStarting = starting.getAndSet(true)
            val previousClient = SessionController.currentClientForTest()
            val previousCancelled = SessionController.connectCancelledForTest()
            val previousPreset = com.mcarplay.app.compat.VehiclePresetRuntime.current
            SessionController.setCurrentClientForTest(client)
            SessionController.setConnectCancelledForTest(false)
            com.mcarplay.app.compat.VehiclePresetRuntime.current =
                com.mcarplay.app.compat.VehiclePreset.TRUMPCHI_GS3_IAP2_WINDOW
            try {
                val intent =
                    object : Intent() {
                        override fun getAction(): String = CarPlayService.ACTION_AUTO_STOP_SESSION
                    }
                assertEquals(Service.START_STICKY, CarPlayService().onStartCommand(intent, 0, 1))
                SessionController.onSenderLinkClosed()
                assertFalse(SessionController.connectCancelledForTest())
                assertTrue("GS3 交接期间仍须占住会话互斥，避免新端点拆掉待 RECORD 的 AirPlay 会话", starting.get())
                assertTrue("只处理 ACL 广播时也不能放行并发端点", handoffOwnsObservation(client))

                // 随后到达的 RFCOMM 关闭也必须幂等，不能把仍未完成的交接所有权释放掉。
                SessionController.onSenderLinkClosed(client.currentEndpoint.observation)
                assertTrue(starting.get())
                assertTrue(handoffOwnsObservation(client))
            } finally {
                com.mcarplay.app.compat.VehiclePresetRuntime.current = previousPreset
                SessionController.setCurrentClientForTest(previousClient)
                SessionController.setConnectCancelledForTest(previousCancelled)
                starting.set(previousStarting)
                client.close()
            }
        }
    }

    private fun handoffOwnsObservation(client: AirPlayClient): Boolean {
        val ownership =
            SessionController::class.java
                .getDeclaredField("handoffOwnership")
                .apply { isAccessible = true }
                .get(SessionController) as SessionHandoffOwnership
        return ownership.owns(client.currentEndpoint.observation)
    }

    @Test
    fun setupHandoffStartsOnlyAfterInitialSetupWriteAndSurvivesDelayedResponse() {
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            val setupResult = AtomicReference<AirPlayClient.SetupInfo?>(null)
            val failure = AtomicReference<Throwable?>(null)
            peer.reply = {}
            val client =
                AirPlayClient(
                    endpoint().copy(
                        airPlayPort = peer.port,
                        receiverSignals = ReceiverProfile.Signals(),
                    ),
                    log = {},
                )
            assertTrue(client.reconnect())
            assertFalse(client.setupHandoffStarted)
            val runner =
                Thread({
                    try {
                        setupResult.set(client.runSetup())
                    } catch (error: Throwable) {
                        failure.set(error)
                    }
                }, "gs3-setup-runner").apply {
                    isDaemon = true
                    start()
                }
            try {
                val setupRequest = peer.next()!!
                assertEquals("SETUP", setupRequest.method)
                assertEquals("/setup", setupRequest.path)
                val waitForWriteState = System.currentTimeMillis() + 2_000
                while (!client.setupHandoffStarted && System.currentTimeMillis() < waitForWriteState) Thread.sleep(5)
                assertTrue("SETUP 写出后、200 响应前必须开启交接窗口", client.setupHandoffStarted)
                setupRequest.respond(200, BinaryPlist.encode(mapOf("eventPort" to 0L)))

                exchangeSetupInfo(peer)
                runner.join(2_000)
                assertFalse(runner.isAlive)
                assertNull(failure.get())
                assertNotNull(setupResult.get())
                assertTrue("控制 TCP 仍存活时，交接窗口应保持开启", client.setupHandoffStarted)

                val recording =
                    Thread(
                        { setupResult.set(if (client.record()) setupResult.get() else null) },
                        "gs3-record-runner",
                    ).apply {
                        isDaemon = true
                        start()
                    }
                val recordRequest = peer.next()!!
                assertEquals("RECORD", recordRequest.method)
                recordRequest.respond(200)
                recording.join(2_000)
                assertFalse(recording.isAlive)
                assertNotNull(setupResult.get())
                assertTrue(client.sessionActive)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun setupHandoffIsClearedAfterRejectedSetupIoFailureAndClose() {
        AirPlayRecordLifecycleTest.Peer().use { peer ->
            peer.reply = {}
            val client =
                AirPlayClient(
                    endpoint().copy(
                        airPlayPort = peer.port,
                        receiverSignals = ReceiverProfile.Signals(),
                    ),
                    log = {},
                )
            try {
                assertTrue(client.reconnect())
                val setupResult = AtomicReference<AirPlayClient.SetupInfo?>(null)
                val setupFailure = AtomicReference<Throwable?>(null)
                val runner =
                    Thread({
                        try {
                            setupResult.set(client.runSetup())
                        } catch (error: Throwable) {
                            setupFailure.set(error)
                        }
                    }, "gs3-rejected-setup").apply {
                        isDaemon = true
                        start()
                    }
                peer.next()!!.respond(403)
                runner.join(2_000)
                assertFalse(runner.isAlive)
                assertNull(setupFailure.get())
                assertNull(setupResult.get())
                assertFalse(client.setupHandoffStarted)
            } finally {
                client.close()
            }
        }

        AirPlayRecordLifecycleTest.Peer().use { peer ->
            peer.reply = {}
            val client =
                AirPlayClient(
                    endpoint().copy(
                        airPlayPort = peer.port,
                        receiverSignals = ReceiverProfile.Signals(),
                    ),
                    log = {},
                )
            try {
                assertTrue(client.reconnect())
                val setupResult = AtomicReference<AirPlayClient.SetupInfo?>(null)
                val setupFailure = AtomicReference<Throwable?>(null)
                val runner =
                    Thread({
                        try {
                            setupResult.set(client.runSetup())
                        } catch (error: Throwable) {
                            setupFailure.set(error)
                        }
                    }, "gs3-io-failed-setup").apply {
                        isDaemon = true
                        start()
                    }
                peer
                    .next()!!
                    .connection.socket
                    .close()
                runner.join(2_000)
                assertFalse(runner.isAlive)
                assertNull(setupFailure.get())
                assertNull(setupResult.get())
                assertFalse(client.setupHandoffStarted)
            } finally {
                client.close()
            }
        }

        AirPlayRecordLifecycleTest.Peer().use { peer ->
            val client =
                AirPlayClient(
                    endpoint().copy(
                        airPlayPort = peer.port,
                        receiverSignals = ReceiverProfile.Signals(),
                    ),
                    log = {},
                )
            try {
                assertTrue(client.reconnect())
                var pending: AirPlayRecordLifecycleTest.Request? = null
                peer.reply = { pending = it }
                val setupResult = AtomicReference<AirPlayClient.SetupInfo?>(null)
                val runner =
                    Thread(
                        {
                            setupResult.set(client.runSetup())
                        },
                        "gs3-close-setup",
                    ).apply {
                        isDaemon = true
                        start()
                    }
                val waitForRequest = System.currentTimeMillis() + 2_000
                while (pending == null && System.currentTimeMillis() < waitForRequest) Thread.sleep(5)
                while (!client.setupHandoffStarted && System.currentTimeMillis() < waitForRequest) Thread.sleep(5)
                assertTrue("关闭前应已进入 SETUP 交接窗口", client.setupHandoffStarted)
                client.close()
                runner.join(2_000)
                assertFalse(runner.isAlive)
                assertNull(setupResult.get())
                assertFalse(client.setupHandoffStarted)
            } finally {
                client.close()
            }
        }

        val closed = setupClient(endpoint())
        setInitialSetupWritten(closed, true)
        assertFalse("没有控制 TCP 时不能进入交接窗口", closed.setupHandoffStarted)
        Socket().use { socket ->
            field("socket").set(closed, socket)
            assertTrue(closed.setupHandoffStarted)
            closed.close()
            assertFalse(closed.setupHandoffStarted)
        }
    }

    private fun exchangeSetupInfo(peer: AirPlayRecordLifecycleTest.Peer) {
        val infoRequest = peer.next()!!
        val info =
            when {
                infoRequest.path == "/info" -> mapOf("displays" to listOf(mapOf("uuid" to "display-test")))
                else -> error("expected /info after SETUP, got ${infoRequest.method} ${infoRequest.path}")
            }
        infoRequest.respond(200, BinaryPlist.encode(info))
    }

    @Test
    fun declaredMediaFormatsDriveReceiverSpecificAudioSelection() {
        val client = AirPlayClient(endpoint(), log = {})
        setInfo(client, listOf(format(102, "media", 1L shl 23)))
        assertEquals(listOf(AudioCodec.AAC_LC), client.audioCandidates().map { it.codec })
        assertEquals(48_000, client.audioCandidates().single().sampleRate)
        val windowsKey = client.receiverIdentity()

        setInfo(client, listOf(format(100, "media", 1L shl 11), format(102, "media", 1L shl 22)))
        assertEquals(AudioCodec.AAC_LC, client.audioCandidates().first().codec)
        assertEquals(44_100, client.audioCandidates().first().sampleRate)
        assertNotEquals(windowsKey, client.receiverIdentity())

        setInfo(client, listOf(format(100, "media", 1L shl 15)))
        assertEquals(AudioCodec.PCM, client.audioCandidates().single().codec)
        assertEquals(48_000, client.audioCandidates().single().sampleRate)
    }

    @Test
    fun preferCompatSkipsAacForUnknownAndOtherReceiverIdentitiesWithoutChangingDefault() {
        val formats =
            listOf(
                format(102, "media", 1L shl 23),
                format(100, "media", (1L shl 15) or (1L shl 11)),
            )
        val identities =
            listOf(
                "unknown" to ReceiverProfile.Signals(),
                "chery" to ReceiverProfile.Signals(manufacturer = "CHERY", model = "Tiggo"),
                "bmw" to ReceiverProfile.Signals(manufacturer = "BMW Group", model = "MGU-44"),
            )
        identities.forEach { (label, signals) ->
            val client = AirPlayClient(endpoint().copy(receiverSignals = signals), log = {})
            try {
                setInfo(client, formats)
                val normal = client.audioCandidates()
                assertEquals("$label 默认候选仍应包含 AAC", AudioCodec.AAC_LC, normal.first().codec)
                assertTrue("$label 默认候选应同时包含 PCM", normal.any { it.codec == AudioCodec.PCM })

                val pcmOnly = client.audioCandidates(preferCompat = true)
                assertTrue("$label preferCompat 必须跳过 AAC", pcmOnly.isNotEmpty() && pcmOnly.none { it.codec == AudioCodec.AAC_LC })
                assertTrue("$label 只允许 type=100", pcmOnly.all { it.streamType == 100L && it.codec == AudioCodec.PCM })
                assertEquals("$label PCM 48k 优先", 48_000, pcmOnly.first().sampleRate)
                assertEquals(listOf(48_000, 44_100), pcmOnly.map { it.sampleRate })
            } finally {
                client.close()
            }
        }

        // 只声明 AAC 的接收端：强制 PCM 不回落到 AAC，而是按协议基线 PCM 48k 尝试，便于直接 A/B。
        val aacOnly = AirPlayClient(endpoint(), log = {})
        try {
            setInfo(aacOnly, listOf(format(102, "media", 1L shl 23)))
            assertEquals(listOf(AudioCodec.AAC_LC), aacOnly.audioCandidates().map { it.codec })
            val forced = aacOnly.audioCandidates(preferCompat = true)
            assertEquals(1, forced.size)
            val baseline = forced.single()
            assertEquals(AudioCodec.PCM, baseline.codec)
            assertEquals(100L, baseline.streamType)
            assertEquals(48_000, baseline.sampleRate)
            assertEquals("media", baseline.audioType)
        } finally {
            aacOnly.close()
        }
    }

    @Test
    fun preferCompatOrdersPcmBy48kBeforeAudioTypeAndMediaBeforeCompatibilityAtSameRate() {
        val client = AirPlayClient(endpoint(), log = {})
        try {
            // compatibility 44.1k + media 48k：48k 必须优先于 audioType 排序。
            setInfo(
                client,
                listOf(
                    format(100, "compatibility", 1L shl 11),
                    format(100, "media", 1L shl 15),
                ),
            )
            val mixedRates = client.audioCandidates(preferCompat = true)
            assertEquals(
                listOf("media" to 48_000, "compatibility" to 44_100),
                mixedRates.map { it.audioType to it.sampleRate },
            )

            // 同采样率 48k：media 优先于 compatibility，同时保留兼容档语义。
            setInfo(
                client,
                listOf(
                    format(100, "compatibility", 1L shl 15),
                    format(100, "media", 1L shl 15),
                ),
            )
            val sameRate = client.audioCandidates(preferCompat = true)
            assertEquals(
                listOf("media" to 48_000, "compatibility" to 48_000),
                sameRate.map { it.audioType to it.sampleRate },
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun audioBaselineSwitchRestoresLegacyFallback() {
        val client = AirPlayClient(endpoint(), log = {})
        setInfo(client, emptyList())
        assertEquals(listOf(AudioCodec.PCM), client.audioCandidates(allowBaseline = true).map { it.codec })
        assertEquals(48_000, client.audioCandidates(allowBaseline = true).single().sampleRate)

        // 只有非媒体档：开关打开后与旧行为一致，可用该档的 PCM
        setInfo(client, listOf(format(100, "telephony", 1L shl 15)))
        assertEquals("telephony", client.audioCandidates(allowBaseline = true).single().audioType)

        // 只有不支持的编码：回退协议基线
        setInfo(client, listOf(format(100, "media", 1L shl 2)))
        assertEquals(AudioCodec.PCM, client.audioCandidates(allowBaseline = true).single().codec)

        // 有可用声明时开关不改变选择
        setInfo(client, listOf(format(102, "media", 1L shl 23)))
        assertEquals(client.audioCandidates(), client.audioCandidates(allowBaseline = true))
    }

    @Test
    fun unsupportedAndTelephonyOnlyCapabilitiesNeverBecomeMediaBaseline() {
        val client = AirPlayClient(endpoint(), log = {})
        assertEquals(1, client.audioCandidates().size)
        setInfo(client, emptyList())
        assertTrue(client.audioCandidates().isEmpty())
        setInfo(client, listOf(format(100, "telephony", 1L shl 15)))
        assertTrue(client.audioCandidates().isEmpty())
        setInfo(client, listOf(format(102, "media", 1L shl 30)))
        assertTrue(client.audioCandidates().isEmpty())
    }

    @Test
    fun oldNetworkLinkCallbacksCannotAuthenticateReplacementConnection() {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            val client = AirPlayClient(endpoint().copy(airPlayPort = server.localPort), log = {})
            try {
                assertTrue(client.reconnect())
                server.accept().use {
                    val obtain = AirPlayClient::class.java.getDeclaredMethod("obtainIapLink").apply { isAccessible = true }
                    val oldLink = obtain.invoke(client) as VirtualIap2Link
                    client.close()
                    assertTrue(client.reconnect())
                    server.accept().use {
                        val newLink = obtain.invoke(client) as VirtualIap2Link
                        field("recordAccepted").setBoolean(client, true)
                        oldLink.onAuthenticationComplete!!.invoke()
                        oldLink.onControlSessionComplete!!.invoke()
                        assertFalse(client.networkHandoffReady)
                        assertFalse(client.mib3ControlSessionDone)
                        newLink.onAuthenticationComplete!!.invoke()
                        assertTrue(client.networkHandoffReady)
                    }
                }
            } finally {
                client.close()
            }
        }
    }

    private fun setInfo(
        client: AirPlayClient,
        formats: List<Map<String, Any>>,
    ) {
        field("negotiatedInfo").set(client, mapOf("audioFormats" to formats))
    }

    private fun format(
        type: Int,
        audioType: String,
        output: Long,
    ): Map<String, Any> = mapOf("type" to type, "audioType" to audioType, "audioOutputFormats" to output)

    private fun modeResource(
        resourceId: Long,
        transferType: Int,
        priority: Int,
        constraint: Int,
    ): Map<String, Long> =
        mapOf(
            "resourceID" to resourceId,
            "transferType" to transferType.toLong(),
            "transferPriority" to priority.toLong(),
            "takeConstraint" to constraint.toLong(),
            "borrowConstraint" to 100L,
        )

    private fun screenSetupReply(): (AirPlayRecordLifecycleTest.Request) -> Unit =
        { request ->
            if (request.method == "SETUP" && request.path == "/") {
                request.respond(
                    200,
                    BinaryPlist.encode(
                        mapOf(
                            "streams" to listOf(mapOf("type" to 110L, "dataPort" to 40_002L)),
                        ),
                    ),
                )
            } else {
                request.respond(200)
            }
        }

    private fun prepareEncryptedConnection(peer: AirPlayRecordLifecycleTest.Peer): ControlCipher {
        val clientWriteKey = ByteArray(32) { 0x11 }
        val receiverWriteKey = ByteArray(32) { 0x22 }
        peer.encryptNewConnections(readerKey = clientWriteKey, writerKey = receiverWriteKey)
        return ControlCipher(readKey = receiverWriteKey, writeKey = clientWriteKey)
    }

    private fun endpoint() =
        Iap2SenderSession.CarPlayEndpoint(
            ssid = "test-lan",
            passphrase = "",
            channel = 0,
            securityType = 0,
            airPlayPort = 17000,
            deviceIdentifier = "test-receiver-instance",
            publicKey = null,
            sourceVersion = "950.7.1",
            ipAddresses = listOf("127.0.0.1"),
            receiverSignals = signals,
        )

    private fun setupClient(
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        log: (String) -> Unit = {},
    ): AirPlayClient =
        AirPlayClient(
            endpoint.copy(
                receiverSignals = endpoint.receiverSignals,
            ),
            log = log,
        )

    @Suppress("UNCHECKED_CAST")
    private fun setInitialSetupWritten(
        client: AirPlayClient,
        value: Boolean,
    ) {
        (field("initialSetupWritten").get(client) as AtomicBoolean).set(value)
    }

    private fun setCompatibilityRuntime(
        name: String,
        value: Boolean,
    ) {
        CompatibilityPrefs::class.java
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .setBoolean(CompatibilityPrefs, value)
    }

    private fun field(name: String) = AirPlayClient::class.java.getDeclaredField(name).apply { isAccessible = true }
}
