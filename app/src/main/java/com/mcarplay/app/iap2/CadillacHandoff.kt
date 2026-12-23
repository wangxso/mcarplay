package com.mcarplay.app.iap2

/** The observed post-reconnect capability list advertises Wi-Fi handoff without 4300/4301. */
internal fun useCadillacWifiHandoff(
    signals: ReceiverProfile.Signals,
    wifiReceived: Boolean,
): Boolean {
    if (!wifiReceived) return false
    if (!signals.manufacturer?.trim().equals("General Motors", ignoreCase = true) ||
        !signals.model?.trim().equals("myCadillac", ignoreCase = true)
    ) {
        return false
    }
    val sends = signals.sendIds ?: return false
    val receives = signals.receiveIds ?: return false
    return Iap2MessageIds.ACCESSORY_WIFI_CONFIGURATION in sends &&
        Iap2MessageIds.CARPLAY_START_SESSION !in sends &&
        Iap2MessageIds.CARPLAY_AVAILABILITY !in receives &&
        receives.containsAll(
            listOf(
                Iap2MessageIds.REQUEST_ACCESSORY_WIFI_CONFIGURATION,
                Iap2MessageIds.DEVICE_TRANSPORT_IDENTIFIER,
                Iap2MessageIds.WIRELESS_CARPLAY_UPDATE,
                Iap2MessageIds.DEVICE_INFORMATION_UPDATE,
                Iap2MessageIds.DEVICE_LANGUAGE_UPDATE,
                Iap2MessageIds.DEVICE_TIME_UPDATE,
                Iap2MessageIds.DEVICE_UUID_UPDATE,
            ),
        )
}
