package com.mcarplay.app.iap2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SavedWifiCredentialStoreTest {
    @Test
    fun encodeAndDecodeRoundTripPreservesSsidPassphraseSecurityAndChannel() {
        val original =
            Iap2SenderSession.WifiConfiguration(
                ssid = " DIRECT-BMW 00001 ",
                passphrase = "secret-passphrase",
                channel = 157,
                securityType = 3,
            )

        val encoded = SavedWifiCredentialStore.encode(original)
        assertNotNull(encoded)
        val decoded = SavedWifiCredentialStore.decode(encoded!!)

        assertEquals(original, decoded)
    }

    @Test
    fun openNetworkAllowsEmptyPassphrase() {
        val open =
            Iap2SenderSession.WifiConfiguration(
                ssid = "CarPlay-Open",
                passphrase = "",
                channel = 36,
                securityType = 0,
            )

        val encoded = SavedWifiCredentialStore.encode(open)
        assertNotNull(encoded)
        assertEquals(open, SavedWifiCredentialStore.decode(encoded!!))
    }

    @Test
    fun securedNetworkRejectsEmptyPassphrase() {
        val invalid =
            Iap2SenderSession.WifiConfiguration(
                ssid = "DIRECT-BMW 00001",
                passphrase = "",
                channel = 157,
                securityType = 3,
            )

        assertNull(SavedWifiCredentialStore.encode(invalid))
    }

    @Test
    fun blankSsidOrInvalidSecurityRejected() {
        assertNull(
            SavedWifiCredentialStore.encode(
                Iap2SenderSession.WifiConfiguration(
                    ssid = "   ",
                    passphrase = "secret",
                    channel = 157,
                    securityType = 3,
                ),
            ),
        )
        assertNull(
            SavedWifiCredentialStore.encode(
                Iap2SenderSession.WifiConfiguration(
                    ssid = "DIRECT-BMW 00001",
                    passphrase = "secret",
                    channel = 157,
                    securityType = 9,
                ),
            ),
        )
        assertNull(SavedWifiCredentialStore.decode("not-json"))
    }

    @Test
    fun keyOfNormalizesMacCaseAndRejectsBlank() {
        assertEquals("wifi_02:00:00:00:00:11", SavedWifiCredentialStore.keyOf(" 02:00:00:00:00:11 "))
        assertNull(SavedWifiCredentialStore.keyOf(null))
        assertNull(SavedWifiCredentialStore.keyOf("   "))
    }
}
