package com.mcarplay.app.airplay

import com.mcarplay.app.airplay.AirPlayRecordLifecycleTest.Peer
import com.mcarplay.app.airplay.AirPlayRecordLifecycleTest.Request
import com.mcarplay.app.compat.ReceiverCompatibility
import com.mcarplay.app.compat.VehiclePreset
import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import com.mcarplay.app.net.WifiMacResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * CT5 A2LL（GM Cinemo）SETUP 500 时的 `macAddress` 自动重试。
 *
 * 实车现象：车机宣告 CarPlay 后重建蓝牙链路，AirPlay SETUP 返回 500。只把 `macAddress`
 * 换成下一个本机 Wi-Fi 地址候选（其余字段与 sessionUUID 不变）即可通过；该重试只对
 * 0x1D01 自报 "General Motors / A2LL" 的接收端启用，其他接收端保持单次 SETUP。
 */
class Ct5SetupMacRetryTest {
    private val candidates =
        listOf(
            WifiMacResolver.Resolved("c2:11:22:33:44:55", "接口硬件地址"),
            WifiMacResolver.Resolved("d2:66:77:88:99:aa", "sysfs"),
            WifiMacResolver.Resolved(WifiMacResolver.PLACEHOLDER_MAC, WifiMacResolver.SOURCE_PLACEHOLDER),
        )

    @Test
    fun ct5A2llRetriesSetup500WithNextMacCandidateKeepingSessionUuids() {
        val setups = CopyOnWriteArrayList<Map<*, *>>()
        val attempts = AtomicInteger()
        Peer().use { peer ->
            peer.reply = { request ->
                when (request.path) {
                    "/setup" -> {
                        setups += request.plist()
                        if (attempts.incrementAndGet() == 1) {
                            request.respond(500)
                        } else {
                            request.respond(200, BinaryPlist.encode(mapOf("eventPort" to 0L)))
                        }
                    }
                    "/info" -> request.respond(200, BinaryPlist.encode(emptyMap<String, Any>()))
                    else -> request.respond(200)
                }
            }
            val logs = CopyOnWriteArrayList<String>()
            val client = client(peer.port, "General Motors", "A2LL", logs)
            client.wifiMacCandidatesForSetup = { candidates }
            try {
                assertTrue(client.reconnect())
                assertNotNull(client.runSetup())
                assertEquals(2, setups.size)
                val first = setups[0]
                val second = setups[1]
                assertEquals("c2:11:22:33:44:55", first["macAddress"])
                assertEquals("d2:66:77:88:99:aa", second["macAddress"])
                assertEquals(first["sessionUUID"], second["sessionUUID"])
                assertEquals(first["sessionCorrelationUUID"], second["sessionCorrelationUUID"])
                assertEquals(first["deviceID"], second["deviceID"])
                assertEquals(first["features"], second["features"])
                assertTrue(logs.any { it.contains("SETUP 500 自动重试 候选 2/3") })
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun nonA2llReceiverKeepsSingleSetupAttemptOn500() {
        val setups = CopyOnWriteArrayList<Map<*, *>>()
        Peer().use { peer ->
            peer.reply = { request ->
                when (request.path) {
                    "/setup" -> {
                        setups += request.plist()
                        request.respond(500)
                    }
                    "/info" -> request.respond(200, BinaryPlist.encode(emptyMap<String, Any>()))
                    else -> request.respond(200)
                }
            }
            val logs = CopyOnWriteArrayList<String>()
            val client = client(peer.port, "CHERY", "Tiggo", logs)
            client.wifiMacCandidatesForSetup = { candidates }
            try {
                assertTrue(client.reconnect())
                assertNull(client.runSetup())
                assertEquals(1, setups.size)
                assertEquals("c2:11:22:33:44:55", setups[0]["macAddress"])
                assertFalse(logs.any { it.contains("SETUP 500 自动重试") })
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun ct5A2llStopsAfterLastCandidateAndKeepsOneSessionUuid() {
        val setups = CopyOnWriteArrayList<Map<*, *>>()
        Peer().use { peer ->
            peer.reply = { request ->
                when (request.path) {
                    "/setup" -> {
                        setups += request.plist()
                        request.respond(500)
                    }
                    "/info" -> request.respond(200, BinaryPlist.encode(emptyMap<String, Any>()))
                    else -> request.respond(200)
                }
            }
            val logs = CopyOnWriteArrayList<String>()
            val client = client(peer.port, "General Motors", "A2LL", logs)
            client.wifiMacCandidatesForSetup = { candidates }
            try {
                assertTrue(client.reconnect())
                assertNull(client.runSetup())
                assertEquals(candidates.map { it.mac }, setups.map { it["macAddress"] })
                assertEquals(1, setups.map { it["sessionUUID"] }.toSet().size)
                assertTrue(logs.any { it.contains("SETUP 500 自动重试 候选 3/3") })
            } finally {
                client.close()
            }
        }
    }

    /** 只对 GM A2LL 打开 SETUP macAddress 上报（候选链前提）；myCadillac 等其他 GM 车机保持原样。 */
    @Test
    fun policyEnablesWifiMacReportingOnlyForGmA2ll() {
        assertTrue(policy("General Motors", "A2LL").reportWifiMacInSetup)
        assertFalse(policy("General Motors", "myCadillac").reportWifiMacInSetup)
        assertFalse(policy("General Motors", "A2").reportWifiMacInSetup)
        assertFalse(policy("BOC", "A2LL").reportWifiMacInSetup)
    }

    private fun policy(
        manufacturer: String,
        model: String,
    ): ReceiverCompatibility.Policy =
        ReceiverCompatibility.resolve(
            ReceiverProfile.Signals(manufacturer = manufacturer, model = model),
            preset = VehiclePreset.AUTO,
        )

    private fun client(
        port: Int,
        manufacturer: String,
        model: String,
        logs: MutableList<String>,
    ) = AirPlayClient(
        Iap2SenderSession.CarPlayEndpoint(
            ssid = "synthetic-lan",
            passphrase = "",
            channel = 0,
            securityType = 0,
            airPlayPort = port,
            deviceIdentifier = null,
            publicKey = null,
            sourceVersion = "320.17.7",
            ipAddresses = listOf("127.0.0.1"),
            receiverSignals = ReceiverProfile.Signals(manufacturer = manufacturer, model = model),
        ),
        log = { line -> logs.add(line) },
    )

    private fun Request.plist(): Map<*, *> = BinaryPlist.parse(body) as Map<*, *>
}
