package com.mcarplay.app.replay

import com.mcarplay.app.iap2.Iap2LinkEngine
import com.mcarplay.app.iap2.Iap2MessageIds
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.WifiCredentialSource
import com.mcarplay.app.transport.Iap2LinkChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class VirtualIap2ReceiverTest {
    @Test
    fun bmwRepeatedSynRetriesCompleteHandshakeAndDeliverEndpoint() {
        val receiver =
            VirtualIap2Receiver(
                VirtualIap2Receiver.Config(
                    initialPeerSequence = 161,
                    extraSynSequences = listOf(191, 40),
                    name = "BMW-87866",
                    model = "iDrive",
                    manufacturer = "BMW",
                ),
            )
        val channel = Iap2LinkChannel(receiver.stream, name = "virtual-bmw", role = Iap2LinkChannel.Role.INITIATOR)
        try {
            val session = Iap2SenderSession(channel, log = {}, bluetoothMac = "5C:40:71:A4:0A:90")
            val endpoint = session.run(timeoutMillis = 10_000L)
            assertEquals("VirtualCar-5G", endpoint.ssid)
            assertEquals(7000, endpoint.airPlayPort)
            assertEquals(3, receiver.synSentCount)
            assertTrue(channel.isAlive)
        } finally {
            channel.close()
            receiver.close()
        }
    }

    @Test
    fun audiLate4301DuringKeepAliveTriggersEndpointUpdate() {
        val receiver =
            VirtualIap2Receiver(
                VirtualIap2Receiver.Config(
                    name = "Audi-MMI",
                    model = "MIB3",
                    manufacturer = "Audi",
                    answerWifi5702 = true,
                    sendStartSession4301 = false,
                    sendIds =
                        intArrayOf(
                            Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION,
                            Iap2MessageIds.CARPLAY_START_SESSION,
                        ),
                ),
            )
        val channel = Iap2LinkChannel(receiver.stream, name = "virtual-audi", role = Iap2LinkChannel.Role.RESPONDER)
        val lateEndpoint = AtomicReference<Iap2SenderSession.CarPlayEndpoint?>()
        val updatedLatch = CountDownLatch(1)
        val session =
            Iap2SenderSession(
                channel,
                log = {},
                bluetoothMac = "5C:40:71:A4:0A:90",
                onEndpointUpdate = { ep ->
                    lateEndpoint.set(ep)
                    updatedLatch.countDown()
                },
            )
        receiver.startHandshake()
        val pumpThread =
            Thread(
                {
                    runCatching { session.pumpIncomingForever() }
                },
                "virtual-audi-pump",
            )
        try {
            val initial = session.run(timeoutMillis = 10_000L)
            assertEquals("VirtualCar-5G", initial.ssid)
            assertEquals(0, initial.airPlayPort)
            assertEquals(WifiCredentialSource.ACCESSORY, initial.wifiCredentialSource)

            pumpThread.start()
            receiver.pushLateStartSession()
            assertTrue("Late 0x4301 must trigger onEndpointUpdate during keep-alive", updatedLatch.await(3, TimeUnit.SECONDS))
            val updated = lateEndpoint.get()!!
            assertEquals(7000, updated.airPlayPort)
            assertEquals("320.17.7", updated.sourceVersion)
            assertEquals("VirtualCar-5G", updated.ssid)
        } finally {
            channel.close()
            receiver.close()
            pumpThread.join(2_000)
        }
    }

    @Test
    fun mfiChallengeRejectionSwitchesLengthAndSucceeds() {
        val receiver =
            VirtualIap2Receiver(
                VirtualIap2Receiver.Config(
                    name = "Generic-HU",
                    model = "MU-1",
                    manufacturer = "GenericOEM",
                    mfiAcceptedLengths = setOf(20),
                    mfiRejectedLengths = setOf(32),
                ),
            )
        val channel = Iap2LinkChannel(receiver.stream, name = "virtual-mfi-switch", role = Iap2LinkChannel.Role.INITIATOR)
        try {
            val session = Iap2SenderSession(channel, log = {}, bluetoothMac = "5C:40:71:A4:0A:90")
            val endpoint = session.run(timeoutMillis = 10_000L)
            assertEquals(listOf(32, 20), receiver.mfiChallengeLengths)
            assertEquals(7000, endpoint.airPlayPort)
            assertTrue(Iap2MessageIds.MFI_AUTHENTICATION_SUCCEEDED in receiver.receivedCsmIds)
        } finally {
            channel.close()
            receiver.close()
        }
    }

    @Test
    fun stopAndWaitZeroRetryWithUnacked4e0eDelivers5703WithoutDead() {
        val b06Sync =
            Iap2LinkEngine.SynchronizationPayload(
                maxOutgoing = 1,
                maxLength = 1024,
                retransmissionTimeoutMillis = 4_000,
                acknowledgementTimeoutMillis = 500,
                maxRetransmissions = 0,
                maxAcknowledgements = 0,
                sessions = listOf(Iap2LinkEngine.SessionDescriptor(Iap2LinkEngine.SESSION_CONTROL, 0, 2)),
            )
        val receiver =
            VirtualIap2Receiver(
                VirtualIap2Receiver.Config(
                    syncPayload = b06Sync,
                    ackMode = VirtualIap2Receiver.AckMode.SKIP_4E0E,
                    name = "GWM-B06",
                    model = "B06",
                    manufacturer = "GreatWall",
                    sendIds = intArrayOf(0xAA06, Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION),
                    receiveIds =
                        intArrayOf(
                            Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION,
                            Iap2MessageIds.DEVICE_INFORMATION_UPDATE,
                            Iap2MessageIds.DEVICE_LANGUAGE_UPDATE,
                            Iap2MessageIds.DEVICE_TIME_UPDATE,
                            Iap2MessageIds.DEVICE_UUID_UPDATE,
                            Iap2MessageIds.WIRELESS_CARPLAY_UPDATE,
                            Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER,
                        ),
                    sendStartSession4301 = false,
                ),
            )
        val channel = Iap2LinkChannel(receiver.stream, name = "virtual-b06", role = Iap2LinkChannel.Role.RESPONDER)
        receiver.startHandshake()
        try {
            val session = Iap2SenderSession(channel, log = {}, bluetoothMac = "5C:40:71:A4:0A:90")
            val endpoint = session.run(timeoutMillis = 10_000L)
            assertEquals("VirtualCar-5G", endpoint.ssid)
            assertEquals(WifiCredentialSource.ACCESSORY, endpoint.wifiCredentialSource)
            assertEquals(1, receiver.transportIdentifierCount)
            assertTrue("Unacked 0x4E0E with zero-retry must not kill link", channel.isAlive)
        } finally {
            channel.close()
            receiver.close()
        }
    }

    @Test
    fun identificationRejected0x1d03FailsCleanlyWithoutHang() {
        val receiver =
            VirtualIap2Receiver(
                VirtualIap2Receiver.Config(
                    sendIdentificationRejected = true,
                    closeOnIdentificationRejected = true,
                ),
            )
        val channel = Iap2LinkChannel(receiver.stream, name = "virtual-1d03", role = Iap2LinkChannel.Role.INITIATOR)
        try {
            val session = Iap2SenderSession(channel, log = {})
            val startMs = System.nanoTime() / 1_000_000L
            try {
                session.run(timeoutMillis = 8_000L)
                fail("Expected IOException when receiver rejects identification with 0x1D03 and closes link")
            } catch (_: IOException) {
                val elapsedMs = System.nanoTime() / 1_000_000L - startMs
                assertTrue("Expected prompt failure without waiting 8s timeout (elapsed=${elapsedMs}ms)", elapsedMs < 4_000L)
                assertTrue(channel.awaitTerminated(2_000L))
            }
        } finally {
            channel.close()
            receiver.close()
        }
    }

    @Test
    fun suddenIgnitionOffDropsLinkAndUnblocksSessionCleanly() {
        val receiver =
            VirtualIap2Receiver(
                VirtualIap2Receiver.Config(
                    dropLinkAfterCsmId = Iap2MessageIds.MFI_AUTHENTICATION_SUCCEEDED,
                ),
            )
        val channel = Iap2LinkChannel(receiver.stream, name = "virtual-ignition-off", role = Iap2LinkChannel.Role.INITIATOR)
        try {
            val session = Iap2SenderSession(channel, log = {})
            val startMs = System.nanoTime() / 1_000_000L
            try {
                session.run(timeoutMillis = 10_000L)
                fail("Expected IOException after simulated ignition-off EOF")
            } catch (_: IOException) {
                val elapsedMs = System.nanoTime() / 1_000_000L - startMs
                assertTrue("Expected prompt unblock on EOF (elapsed=${elapsedMs}ms)", elapsedMs < 5_000L)
                assertTrue(channel.awaitTerminated(2_000L))
            }
        } finally {
            channel.close()
            receiver.close()
        }
    }

    @Test
    fun virtualIap2SessionExportsRedactedTranscriptWithZeroSecretLeak() {
        val secretSsid = "TopSecretCarAP-99"
        val secretPsk = "TopSecretPass77"
        val secretMac = "DE:AD:BE:EF:11:22"
        val secretSerial = "HU-SERIAL-9988"
        val receiver =
            VirtualIap2Receiver(
                VirtualIap2Receiver.Config(
                    name = "OwnerPrivateCar",
                    serialNumber = secretSerial,
                    wifiSsid = secretSsid,
                    wifiPassphrase = secretPsk,
                    deviceIdentifier = secretMac,
                ),
            )
        val channel = Iap2LinkChannel(receiver.stream, name = "virtual-redact", role = Iap2LinkChannel.Role.INITIATOR)
        try {
            val session = Iap2SenderSession(channel, log = {}, bluetoothMac = secretMac)
            val endpoint = session.run(timeoutMillis = 10_000L)
            assertEquals(secretSsid, endpoint.ssid)

            val redacted =
                receiver.buildRedactedTranscript(
                    scenario = "virtual_iap2_bringup",
                    meta = mapOf("ssid" to secretSsid, "passphrase" to secretPsk, "mac" to secretMac),
                    knownNames = listOf("OwnerPrivateCar"),
                )
            val jsonl = redacted.toJsonl()
            listOf(secretSsid, secretPsk, secretMac, secretSerial, "OwnerPrivateCar").forEach { secret ->
                assertFalse("Raw secret leaked: $secret", jsonl.contains(secret))
                assertFalse("Hex secret leaked: $secret", jsonl.contains(secret.encodeToByteArray().toHexString()))
            }
            assertTrue(redacted.redacted)
            assertTrue(redacted.entries.isNotEmpty())
        } finally {
            channel.close()
            receiver.close()
        }
    }
}
