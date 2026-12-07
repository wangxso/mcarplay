package com.mcarplay.app.media

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Receives AMap Auto standard navigation broadcasts and publishes to [NavigationGuidanceState]. */
class AmapBroadcastReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context?,
        intent: Intent?,
    ) {
        when (val result = AmapBroadcastParser.parseIntent(intent)) {
            is AmapBroadcastParser.ParseResult.Update ->
                NavigationGuidanceState.publish(NavigationGuidanceState.Source.AMAP_BROADCAST, result.guidance)

            AmapBroadcastParser.ParseResult.Clear ->
                NavigationGuidanceState.clearSource(NavigationGuidanceState.Source.AMAP_BROADCAST)

            null -> Unit
        }
    }

    companion object {
        const val ACTION = AmapBroadcastParser.ACTION_SEND
    }
}
