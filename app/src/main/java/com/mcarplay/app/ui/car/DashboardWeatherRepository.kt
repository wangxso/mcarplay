package com.mcarplay.app.ui.car

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.CancellationSignal
import androidx.core.content.ContextCompat
import com.mcarplay.app.R
import com.mcarplay.app.settings.InternetNetwork
import com.mcarplay.app.settings.InternetNetworkPolicy
import com.mcarplay.app.settings.InternetNetworkPrefs
import com.mcarplay.app.shizuku.ShizukuGate
import com.mcarplay.app.util.Bg
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

internal enum class DashboardWeatherKind(
    val labelRes: Int,
) {
    CLEAR(R.string.car_weather_clear),
    PARTLY_CLOUDY(R.string.car_weather_partly_cloudy),
    CLOUDY(R.string.car_weather_cloudy),
    FOG(R.string.car_weather_fog),
    DRIZZLE(R.string.car_weather_drizzle),
    RAIN(R.string.car_weather_rain),
    SNOW(R.string.car_weather_snow),
    THUNDERSTORM(R.string.car_weather_thunder),
}

internal data class DashboardWeatherSnapshot(
    val tempC: Int,
    val apparentTempC: Int,
    val highC: Int,
    val lowC: Int,
    val humidityPct: Int,
    val precipProbPct: Int?,
    val kind: DashboardWeatherKind,
    val city: String?,
    val updatedAtMs: Long,
)

internal sealed interface DashboardWeatherLoadResult {
    data object NoPermission : DashboardWeatherLoadResult

    data class Ready(
        val snapshot: DashboardWeatherSnapshot,
    ) : DashboardWeatherLoadResult

    data class Error(
        val cached: DashboardWeatherSnapshot?,
    ) : DashboardWeatherLoadResult
}

internal data class WeatherNetworkCandidate<T>(
    val token: T,
    val isBoundProjectionWifi: Boolean,
    val isSystemDefault: Boolean,
    val hasInternet: Boolean,
    val isValidated: Boolean,
    val isCellular: Boolean,
    val isWifi: Boolean,
)

internal fun <T> pickWeatherNetwork(
    preference: InternetNetwork,
    candidates: List<WeatherNetworkCandidate<T>>,
): T? {
    val internet = candidates.filter { it.hasInternet }
    if (internet.isEmpty()) return null
    val picked =
        when (preference) {
            InternetNetwork.AUTO ->
                internet.firstOrNull { !it.isBoundProjectionWifi && it.isSystemDefault && it.isValidated }
                    ?: internet.firstOrNull { !it.isBoundProjectionWifi && it.isCellular && it.isValidated }
                    ?: internet.firstOrNull { !it.isBoundProjectionWifi && it.isValidated }
                    ?: internet.firstOrNull { it.isSystemDefault && it.isValidated }
                    ?: internet.firstOrNull { it.isValidated }
                    ?: internet.firstOrNull { !it.isBoundProjectionWifi }

            InternetNetwork.PHONE ->
                internet.firstOrNull { !it.isBoundProjectionWifi && it.isSystemDefault && it.isValidated }
                    ?: internet.firstOrNull { !it.isBoundProjectionWifi && it.isCellular && it.isValidated }
                    ?: internet.firstOrNull { !it.isBoundProjectionWifi && it.isValidated }
                    ?: internet.firstOrNull { !it.isBoundProjectionWifi && it.isCellular }
                    ?: internet.firstOrNull { !it.isBoundProjectionWifi }
                    ?: internet.firstOrNull { it.isValidated }

            InternetNetwork.CAR ->
                internet.firstOrNull { it.isBoundProjectionWifi && it.isValidated }
                    ?: internet.firstOrNull { it.isWifi && it.isValidated }
                    ?: internet.firstOrNull { it.isSystemDefault && it.isValidated }
                    ?: internet.firstOrNull { it.isValidated }
                    ?: internet.firstOrNull { it.isBoundProjectionWifi }
        }
    return (picked ?: internet.firstOrNull())?.token
}

internal fun weatherKindForWmoCode(code: Int): DashboardWeatherKind =
    when (code) {
        0 -> DashboardWeatherKind.CLEAR
        1, 2 -> DashboardWeatherKind.PARTLY_CLOUDY
        3 -> DashboardWeatherKind.CLOUDY
        45, 48 -> DashboardWeatherKind.FOG
        in 51..57 -> DashboardWeatherKind.DRIZZLE
        in 61..67, in 80..82 -> DashboardWeatherKind.RAIN
        in 71..77, 85, 86 -> DashboardWeatherKind.SNOW
        in 95..99 -> DashboardWeatherKind.THUNDERSTORM
        else -> DashboardWeatherKind.CLOUDY
    }

internal fun buildOpenMeteoUrl(
    latitude: Double,
    longitude: Double,
): String =
    String.format(
        Locale.US,
        "https://api.open-meteo.com/v1/forecast?latitude=%.2f&longitude=%.2f" +
            "&current=temperature_2m,apparent_temperature,weather_code,relative_humidity_2m" +
            "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
            "&timezone=auto&forecast_days=1",
        latitude,
        longitude,
    )

internal fun parseOpenMeteoWeather(
    json: String,
    city: String?,
    updatedAtMs: Long,
): DashboardWeatherSnapshot? =
    runCatching {
        val root = JSONObject(json)
        val current = root.getJSONObject("current")
        val temp = current.getDouble("temperature_2m").roundToInt()
        val apparent = current.optDouble("apparent_temperature", temp.toDouble()).roundToInt()
        val weatherCode = current.optInt("weather_code", 3)
        val humidity = current.optInt("relative_humidity_2m", 0).coerceIn(0, 100)

        val daily = root.optJSONObject("daily")
        val high = daily?.optJSONArray("temperature_2m_max")?.optDouble(0, temp.toDouble())?.roundToInt() ?: temp
        val low = daily?.optJSONArray("temperature_2m_min")?.optDouble(0, temp.toDouble())?.roundToInt() ?: temp
        val precipArray = daily?.optJSONArray("precipitation_probability_max")
        val precipProb =
            if (precipArray != null && precipArray.length() > 0 && !precipArray.isNull(0)) {
                precipArray.optInt(0).coerceIn(0, 100)
            } else {
                null
            }

        DashboardWeatherSnapshot(
            tempC = temp,
            apparentTempC = apparent,
            highC = maxOf(high, low),
            lowC = minOf(high, low),
            humidityPct = humidity,
            precipProbPct = precipProb,
            kind = weatherKindForWmoCode(weatherCode),
            city = city?.takeIf { it.isNotBlank() },
            updatedAtMs = updatedAtMs,
        )
    }.getOrNull()

internal class DashboardWeatherRepository(
    private val appContext: Context,
) {
    private val prefs by lazy { appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    @Volatile
    private var inFlight = false

    @Volatile
    private var lastAttemptAtMs = 0L

    fun hasLocationPermission(): Boolean {
        val fine =
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        val coarse =
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    fun cached(): DashboardWeatherSnapshot? {
        if (!prefs.contains(KEY_UPDATED_AT)) return null
        val kindName = prefs.getString(KEY_KIND, null) ?: return null
        val kind = runCatching { DashboardWeatherKind.valueOf(kindName) }.getOrNull() ?: return null
        val precip = if (prefs.contains(KEY_PRECIP)) prefs.getInt(KEY_PRECIP, 0) else null
        return DashboardWeatherSnapshot(
            tempC = prefs.getInt(KEY_TEMP, 0),
            apparentTempC = prefs.getInt(KEY_APPARENT, 0),
            highC = prefs.getInt(KEY_HIGH, 0),
            lowC = prefs.getInt(KEY_LOW, 0),
            humidityPct = prefs.getInt(KEY_HUMIDITY, 0),
            precipProbPct = precip,
            kind = kind,
            city = prefs.getString(KEY_CITY, null)?.takeIf { it.isNotBlank() },
            updatedAtMs = prefs.getLong(KEY_UPDATED_AT, 0L),
        )
    }

    fun refresh(
        force: Boolean,
        onResult: (DashboardWeatherLoadResult) -> Unit,
    ) {
        if (!hasLocationPermission()) {
            onResult(DashboardWeatherLoadResult.NoPermission)
            return
        }
        val existing = cached()
        val now = System.currentTimeMillis()
        if (!force && existing != null && now - existing.updatedAtMs < AUTO_CACHE_TTL_MS) {
            onResult(DashboardWeatherLoadResult.Ready(existing))
            return
        }
        val minInterval = if (force) MANUAL_THROTTLE_MS else AUTO_CACHE_TTL_MS
        if (inFlight || (lastAttemptAtMs > 0L && now - lastAttemptAtMs < minInterval)) {
            onResult(existing?.let { DashboardWeatherLoadResult.Ready(it) } ?: DashboardWeatherLoadResult.Error(null))
            return
        }
        inFlight = true
        lastAttemptAtMs = now
        Bg.run("dashboard-weather") {
            try {
                val location = resolveLocation()
                if (location == null) {
                    onResult(DashboardWeatherLoadResult.Error(cached()))
                    return@run
                }
                // Weather only needs a rough position; keep it near 1 km for both the API and Geocoder.
                val latitude = (location.latitude * 100).roundToInt() / 100.0
                val longitude = (location.longitude * 100).roundToInt() / 100.0
                val json = fetchJson(buildOpenMeteoUrl(latitude, longitude))
                val city = resolveCityName(latitude, longitude) ?: cached()?.city
                val parsed = json?.let { parseOpenMeteoWeather(it, city, System.currentTimeMillis()) }
                if (parsed != null) {
                    save(parsed)
                    onResult(DashboardWeatherLoadResult.Ready(parsed))
                } else {
                    onResult(DashboardWeatherLoadResult.Error(cached()))
                }
            } finally {
                inFlight = false
            }
        }
    }

    private fun save(snapshot: DashboardWeatherSnapshot) {
        prefs
            .edit()
            .putInt(KEY_TEMP, snapshot.tempC)
            .putInt(KEY_APPARENT, snapshot.apparentTempC)
            .putInt(KEY_HIGH, snapshot.highC)
            .putInt(KEY_LOW, snapshot.lowC)
            .putInt(KEY_HUMIDITY, snapshot.humidityPct)
            .apply {
                if (snapshot.precipProbPct != null) {
                    putInt(KEY_PRECIP, snapshot.precipProbPct)
                } else {
                    remove(KEY_PRECIP)
                }
                if (snapshot.city != null) {
                    putString(KEY_CITY, snapshot.city)
                } else {
                    remove(KEY_CITY)
                }
            }.putString(KEY_KIND, snapshot.kind.name)
            .putLong(KEY_UPDATED_AT, snapshot.updatedAtMs)
            .apply()
    }

    @SuppressLint("MissingPermission")
    private fun resolveLocation(): Location? {
        if (!hasLocationPermission()) return null
        val manager = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val providers =
            listOf(
                LocationManager.FUSED_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.GPS_PROVIDER,
            )
        val bestLast =
            providers
                .mapNotNull { provider -> runCatching { manager.getLastKnownLocation(provider) }.getOrNull() }
                .maxByOrNull { it.time }
        if (bestLast != null && System.currentTimeMillis() - bestLast.time <= LOCATION_MAX_AGE_MS) {
            return bestLast
        }
        val activeProvider =
            providers.firstOrNull { provider ->
                runCatching { manager.isProviderEnabled(provider) }.getOrDefault(false)
            } ?: return bestLast
        val fresh = AtomicReference<Location?>(null)
        val latch = CountDownLatch(1)
        val cancel = CancellationSignal()
        runCatching {
            manager.getCurrentLocation(
                activeProvider,
                cancel,
                ContextCompat.getMainExecutor(appContext),
            ) { loc ->
                fresh.set(loc)
                latch.countDown()
            }
        }.onFailure {
            latch.countDown()
        }
        if (!latch.await(LOCATION_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            cancel.cancel()
        }
        return fresh.get() ?: bestLast
    }

    private fun fetchJson(url: String): String? =
        runCatching {
            val selectedNetwork = selectWeatherNetwork()
            val rawConnection =
                if (selectedNetwork != null) {
                    selectedNetwork.openConnection(URL(url))
                } else {
                    URL(url).openConnection()
                }
            val connection =
                (rawConnection as HttpURLConnection).apply {
                    connectTimeout = HTTP_CONNECT_TIMEOUT_MS
                    readTimeout = HTTP_READ_TIMEOUT_MS
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "mcarplay-dashboard")
                }
            try {
                if (connection.responseCode !in 200..299) return null
                connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } finally {
                connection.disconnect()
            }
        }.getOrNull()

    private fun selectWeatherNetwork(): Network? {
        val stored = runCatching { InternetNetworkPrefs.get(appContext) }.getOrDefault(InternetNetworkPrefs.DEFAULT)
        val shizukuReady =
            runCatching { ShizukuGate.state(appContext) == ShizukuGate.State.READY }.getOrDefault(false)
        val preference = InternetNetworkPolicy.effective(stored, shizukuReady)
        val manager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        val active =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                runCatching { manager.activeNetwork }.getOrNull()
            } else {
                null
            }
        val bound =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                runCatching { manager.boundNetworkForProcess }.getOrNull()
            } else {
                null
            }
        val networks = LinkedHashSet<Network>()
        active?.let { networks += it }
        bound?.let { networks += it }
        @Suppress("DEPRECATION")
        runCatching { manager.allNetworks }.getOrNull()?.forEach { networks += it }

        val candidates =
            networks.mapNotNull { network ->
                val caps = runCatching { manager.getNetworkCapabilities(network) }.getOrNull() ?: return@mapNotNull null
                val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                WeatherNetworkCandidate(
                    token = network,
                    isBoundProjectionWifi = network == bound && isWifi,
                    isSystemDefault = network == active,
                    hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                    isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    isCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                    isWifi = isWifi,
                )
            }
        return pickWeatherNetwork(preference, candidates)
    }

    private fun resolveCityName(
        latitude: Double,
        longitude: Double,
    ): String? {
        if (!Geocoder.isPresent()) return null
        val geocoder = Geocoder(appContext, Locale.getDefault())
        return if (Build.VERSION.SDK_INT >= 33) {
            val ref = AtomicReference<String?>(null)
            val latch = CountDownLatch(1)
            runCatching {
                geocoder.getFromLocation(latitude, longitude, 1) { addresses ->
                    val addr = addresses.firstOrNull()
                    ref.set(addr?.subLocality?.takeIf { it.isNotBlank() } ?: addr?.locality ?: addr?.adminArea)
                    latch.countDown()
                }
            }.onFailure { latch.countDown() }
            latch.await(GEOCODE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            ref.get()
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                val addr = geocoder.getFromLocation(latitude, longitude, 1)?.firstOrNull()
                addr?.subLocality?.takeIf { it.isNotBlank() } ?: addr?.locality ?: addr?.adminArea
            }.getOrNull()
        }
    }

    private companion object {
        const val PREFS_NAME = "dashboard_weather"
        const val KEY_TEMP = "temp_c"
        const val KEY_APPARENT = "apparent_c"
        const val KEY_HIGH = "high_c"
        const val KEY_LOW = "low_c"
        const val KEY_HUMIDITY = "humidity"
        const val KEY_PRECIP = "precip_prob"
        const val KEY_KIND = "kind"
        const val KEY_CITY = "city"
        const val KEY_UPDATED_AT = "updated_at"
        const val AUTO_CACHE_TTL_MS = 20 * 60_000L
        const val MANUAL_THROTTLE_MS = 15_000L
        const val LOCATION_MAX_AGE_MS = 60 * 60_000L
        const val LOCATION_TIMEOUT_MS = 5_000L
        const val GEOCODE_TIMEOUT_MS = 3_000L
        const val HTTP_CONNECT_TIMEOUT_MS = 10_000
        const val HTTP_READ_TIMEOUT_MS = 12_000
    }
}
