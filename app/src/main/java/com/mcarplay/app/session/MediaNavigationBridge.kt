package com.mcarplay.app.session

import android.content.Context
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.mcarplay.app.airplay.AirPlayClient
import com.mcarplay.app.media.AmapBroadcastReceiver
import com.mcarplay.app.media.MediaSessionsState
import com.mcarplay.app.media.MediaToNowPlaying
import com.mcarplay.app.media.NavigationGuidanceState

/**
 * Connects [MediaSessionsState] and [NavigationGuidanceState] (including dynamic AMap broadcast
 * reception) to the active [AirPlayClient] iAP2 media/navigation pipelines.
 *
 * All listeners and broadcast receivers are torn down on [detach] so retired attempts never leak.
 */
internal class MediaNavigationBridge(
    private val log: (String) -> Unit = {},
) {
    private val lock = Any()
    private var attachedClient: AirPlayClient? = null
    private var attachedContext: Context? = null
    private var mediaListener: (() -> Unit)? = null
    private var navListener: (() -> Unit)? = null
    private var amapReceiver: AmapBroadcastReceiver? = null

    fun attach(
        context: Context,
        client: AirPlayClient,
    ) {
        val appContext = context.applicationContext
        val mListener: () -> Unit
        val nListener: () -> Unit
        synchronized(lock) {
            detachLocked()
            attachedClient = client
            attachedContext = appContext
            client.onNowPlayingSeek = { posMs -> MediaSessionsState.requestSeek(posMs) }

            mListener = { pushMedia(client) }
            nListener = { pushNavigation(client) }
            mediaListener = mListener
            navListener = nListener

            val receiver = AmapBroadcastReceiver()
            runCatching {
                ContextCompat.registerReceiver(
                    appContext,
                    receiver,
                    IntentFilter(AmapBroadcastReceiver.ACTION),
                    ContextCompat.RECEIVER_EXPORTED,
                )
                amapReceiver = receiver
            }.onFailure { err ->
                log("NAV: 广播接收器注册失败：${err.message}")
            }

            MediaSessionsState.addListener(mListener)
            NavigationGuidanceState.addListener(nListener)
        }
        pushMedia(client)
        pushNavigation(client)
    }

    fun detach() {
        synchronized(lock) {
            detachLocked()
        }
    }

    private fun detachLocked() {
        mediaListener?.let(MediaSessionsState::removeListener)
        mediaListener = null
        navListener?.let(NavigationGuidanceState::removeListener)
        navListener = null
        val receiver = amapReceiver
        val ctx = attachedContext
        amapReceiver = null
        attachedContext = null
        if (receiver != null && ctx != null) {
            runCatching { ctx.unregisterReceiver(receiver) }
        }
        attachedClient?.onNowPlayingSeek = null
        attachedClient = null
    }

    private fun pushMedia(client: AirPlayClient) {
        if (synchronized(lock) { attachedClient !== client }) return
        val converted = MediaToNowPlaying.convert(MediaSessionsState.nowPlaying)
        client.updateNowPlaying(converted.state, converted.artworkJpeg, converted.artworkKey)
    }

    private fun pushNavigation(client: AirPlayClient) {
        if (synchronized(lock) { attachedClient !== client }) return
        client.updateRouteGuidance(NavigationGuidanceState.current)
    }
}
