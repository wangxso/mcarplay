package com.mcarplay.app.session

import com.mcarplay.app.iap2.Iap2SenderSession
import com.mcarplay.app.iap2.WifiCredentialSource

internal class DiscoveryWifiRetry {
    private var lastRound = 0L

    @Synchronized
    private fun claim(round: Long): Boolean {
        if (round <= lastRound) return false
        lastRound = round
        return true
    }

    fun <Network : Any> await(
        round: Long,
        scope: AttemptScope,
        current: () -> Boolean,
        probe: (Long) -> Network?,
        now: () -> Long,
        sleep: (Long) -> Boolean,
    ): Network? {
        fun eligible() = scope.canRecoverWifiLoss && current()
        if (!eligible() || !claim(round)) return null
        val deadline = now() + 4_000L
        while (eligible() && now() < deadline) {
            val candidate = probe((deadline - now()).coerceAtLeast(0L))
            if (!eligible() || now() >= deadline) return null
            if (candidate != null) return candidate
            if (!sleep(minOf(200L, deadline - now()).coerceAtLeast(1L))) return null
        }
        return null
    }

    fun endpointForRediscovery(endpoint: Iap2SenderSession.CarPlayEndpoint): Iap2SenderSession.CarPlayEndpoint =
        endpoint.copy(
            passphrase = "",
            wifiCredentialSource = WifiCredentialSource.CURRENT_NETWORK,
            ipAddresses = emptyList(),
            airPlayPort = 0,
            portIsFallback = false,
        )
}
