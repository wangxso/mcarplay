package com.mcarplay.app.settings

import android.content.Context

/** Which network may carry Internet traffic while the car hotspot is in use. */
enum class InternetNetwork(
    val storageValue: String,
) {
    /** Resolve from Shizuku readiness: phone-priority when ready, Android default WLAN rules otherwise. */
    AUTO("auto"),
    PHONE("phone"),
    CAR("car"),
}

/**
 * Internet routing preference for the next connection.
 *
 * `PHONE` (default) keeps the pre-3-state zero-regression behavior: car Wi-Fi is used only
 * for projection and other apps keep the system default network (usually cellular).
 * `AUTO` is an explicit opt-in that resolves once at session start from Shizuku readiness:
 * with Shizuku ready it prefers phone cellular data (app-private/local-only join), and
 * without Shizuku it follows Android's default WLAN rules so an existing validated Wi-Fi or
 * trusted suggestion can be reused. `PHONE` and `CAR` are explicit choices and stay locked
 * even if Shizuku stops. Existing persisted `"phone"` / `"car"` values keep their exact meaning.
 */
object InternetNetworkPrefs {
    val DEFAULT = InternetNetwork.PHONE

    private const val PREFS_NAME = "settings"
    private const val KEY_NETWORK = "internet_network"

    fun get(context: Context): InternetNetwork =
        parse(
            context
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_NETWORK, null),
        )

    fun set(
        context: Context,
        network: InternetNetwork,
    ) {
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_NETWORK, network.storageValue)
            .apply()
    }

    internal fun parse(value: String?): InternetNetwork = InternetNetwork.entries.firstOrNull { it.storageValue == value } ?: DEFAULT
}

/** Pure join-path policy, kept separate from Android APIs so it is unit-testable. */
object InternetNetworkPolicy {
    /** Resolve AUTO against the current Shizuku readiness; explicit choices never flip. */
    fun effective(
        network: InternetNetwork,
        shizukuReady: Boolean,
    ): InternetNetwork =
        when (network) {
            InternetNetwork.AUTO -> if (shizukuReady) InternetNetwork.PHONE else InternetNetwork.CAR
            InternetNetwork.PHONE -> InternetNetwork.PHONE
            InternetNetwork.CAR -> InternetNetwork.CAR
        }

    /** The silent system-level join is available only in resolved car mode with Shizuku. */
    fun useSystemWifi(
        network: InternetNetwork,
        shizukuReady: Boolean,
    ): Boolean = effective(network, shizukuReady) == InternetNetwork.CAR && shizukuReady

    /** Resolved car mode (including AUTO without Shizuku) may adopt an existing system Wi-Fi. */
    fun allowExistingSystemWifi(
        network: InternetNetwork,
        shizukuReady: Boolean,
    ): Boolean = effective(network, shizukuReady) == InternetNetwork.CAR

    /** Only resolved car mode with Shizuku may use connect-network fallbacks that save the hotspot. */
    fun allowSystemFallback(
        network: InternetNetwork,
        shizukuReady: Boolean,
    ): Boolean = effective(network, shizukuReady) == InternetNetwork.CAR && shizukuReady

    /**
     * Experimental Shizuku temporary join (default off): resolved phone-priority mode
     * with Shizuku ready may create and bind an owned `allowAutojoin=false` configuration.
     * This applies to both AUTO (with Shizuku) and explicit PHONE; car mode never uses it.
     */
    fun useTemporarySilentWifi(
        network: InternetNetwork,
        shizukuReady: Boolean,
        experimentEnabled: Boolean,
    ): Boolean = effective(network, shizukuReady) == InternetNetwork.PHONE && shizukuReady && experimentEnabled

    /**
     * Experimental phone-priority specifier-first join (default off): resolved phone-priority
     * mode tries the app-private `WifiNetworkSpecifier` before the persistent-MAC suggestion.
     *
     * [network] must be the resolved preference (AUTO already frozen to PHONE/CAR), matching the
     * other join-order predicates. Rationale (#311): while a specifier request holds the primary
     * STA, `WifiNetworkFactory` disables auto-join (`setSpecificNetworkRequestInProgress`), so a
     * validated saved network that comes into range cannot make the system drop the car hotspot.
     * An untrusted local-only suggestion stays auto-joinable and is the lowest-ranked Wi-Fi
     * candidate, so it can be re-selected away mid-session. The persistent-MAC suggestion
     * remains the fallback when the specifier is unavailable; car mode keeps suggestion first.
     */
    fun usePhoneSpecifierFirst(
        network: InternetNetwork,
        specifierEnabled: Boolean,
    ): Boolean = network == InternetNetwork.PHONE && specifierEnabled
}
