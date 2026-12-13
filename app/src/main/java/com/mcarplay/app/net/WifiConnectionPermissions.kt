package com.mcarplay.app.net

import android.Manifest
import android.os.Build

internal object WifiConnectionPermissions {
    fun requiredRuntimePermissions(apiLevel: Int): List<String> =
        buildList {
            if (apiLevel >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
}
