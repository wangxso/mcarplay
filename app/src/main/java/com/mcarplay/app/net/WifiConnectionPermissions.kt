package com.mcarplay.app.net

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.location.LocationManagerCompat

internal object WifiConnectionPermissions {
    fun requiredRuntimePermissions(apiLevel: Int): List<String> =
        buildList {
            if (apiLevel >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun essentialRuntimePermissions(apiLevel: Int): List<String> =
        if (apiLevel >= Build.VERSION_CODES.TIRAMISU) {
            listOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun canReadWifiSsid(context: Context): Boolean {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val locationManager = context.getSystemService(LocationManager::class.java) ?: return false
        return runCatching { LocationManagerCompat.isLocationEnabled(locationManager) }.getOrDefault(false)
    }

    fun identitySettingsIntent(context: Context): Intent {
        val precise = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val settings =
            if (precise && !canReadWifiSsid(context)) {
                Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
            }
        return settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
