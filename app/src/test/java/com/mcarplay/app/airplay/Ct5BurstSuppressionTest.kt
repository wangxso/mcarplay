package com.mcarplay.app.airplay

import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.ReceiverProfile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 未声明突发抑制的启用条件：只认 GM A2LL 自报身份，其他接收端保持原突发。 */
class Ct5BurstSuppressionTest {
    @Test
    fun suppressesUndeclaredBurstOnlyForGmA2llIdentity() {
        assertTrue(client("General Motors", "A2LL").isCt5A2llReceiver())
        assertFalse(client("General Motors", "myCadillac").isCt5A2llReceiver())
        assertFalse(client("General Motors", "A2").isCt5A2llReceiver())
        assertFalse(client("General Motors", "B2LL").isCt5A2llReceiver())
        assertFalse(client("BOC", "A2LL").isCt5A2llReceiver())
        assertFalse(client("", null).isCt5A2llReceiver())
    }

    private fun client(
        manufacturer: String?,
        model: String?,
    ) = AirPlayClient(
        Iap2SenderSession.CarPlayEndpoint(
            ssid = "synthetic-lan",
            passphrase = "",
            channel = 0,
            securityType = 0,
            airPlayPort = 7000,
            deviceIdentifier = null,
            publicKey = null,
            sourceVersion = null,
            ipAddresses = listOf("127.0.0.1"),
            receiverSignals = ReceiverProfile.Signals(manufacturer = manufacturer, model = model),
        ),
        log = {},
    )
}
