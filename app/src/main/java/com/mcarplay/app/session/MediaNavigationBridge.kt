package com.mcarplay.app.session

import android.content.Context
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.mcarplay.app.airplay.MediaNavigationTarget
import com.mcarplay.app.media.AmapBroadcastReceiver
import com.mcarplay.app.media.CarLifeHudState
import com.mcarplay.app.media.MediaSessionsState
import com.mcarplay.app.media.MediaToNowPlaying
import com.mcarplay.app.media.NavigationGuidanceState
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Connects [MediaSessionsState], [NavigationGuidanceState] (including dynamic AMap broadcast
 * reception) and the optional CarWith HUD path ([CarLifeHudState]) to the active [AirPlayClient]
 * iAP2 media/navigation pipelines.
 *
 * CarWith's structured cue has priority while present. When it clears, the bridge immediately
 * republishes the Android notification/AMap snapshot or null, so a stale HUD arrow can never
 * survive its source.
 *
 * All listeners and broadcast receivers are torn down on [detach] so retired attempts never leak.
 */
internal class MediaNavigationBridge(
    private val log: (String) -> Unit = {},
    private val enableCarLifeHud: Boolean = false,
) {
    private val lock = Any()
    private var attachedClient: MediaNavigationTarget? = null
    private var attachedContext: Context? = null
    private var mediaListener: (() -> Unit)? = null
    private var navListener: (() -> Unit)? = null
    private var hudListener: (() -> Unit)? = null
    private var amapReceiver: AmapBroadcastReceiver? = null
    private var mediaExecutor: ExecutorService? = null
    private var navExecutor: ExecutorService? = null

    fun attach(
        context: Context,
        client: MediaNavigationTarget,
    ) {
        val appContext = context.applicationContext
        val mListener: () -> Unit
        val nListener: () -> Unit
        synchronized(lock) {
            detachLocked()
            attachedClient = client
            attachedContext = appContext
            client.onNowPlayingSeek = { posMs -> MediaSessionsState.requestSeek(posMs) }

            val mediaDispatcher = newDispatcher("media-nav-media")
            val navDispatcher = newDispatcher("media-nav-nav")
            mediaExecutor = mediaDispatcher
            navExecutor = navDispatcher
            mListener = { mediaDispatcher.executePush("媒体") { pushMedia(client) } }
            nListener = { navDispatcher.executePush("导航") { pushNavigation(client) } }
            mediaListener = mListener
            navListener = nListener
            if (enableCarLifeHud) {
                val listener = { navDispatcher.executePush("导航") { pushNavigation(client) } }
                hudListener = listener
                CarLifeHudState.addListener(listener)
            }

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
            mediaDispatcher.executePush("媒体") { pushMedia(client) }
            navDispatcher.executePush("导航") { pushNavigation(client) }
        }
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
        hudListener?.let(CarLifeHudState::removeListener)
        hudListener = null
        val receiver = amapReceiver
        val ctx = attachedContext
        amapReceiver = null
        attachedContext = null
        if (receiver != null && ctx != null) {
            runCatching { ctx.unregisterReceiver(receiver) }
            NavigationGuidanceState.clearSource(NavigationGuidanceState.Source.AMAP_BROADCAST)
        }
        attachedClient?.onNowPlayingSeek = null
        attachedClient = null
        mediaExecutor?.shutdownNow()
        navExecutor?.shutdownNow()
        mediaExecutor = null
        navExecutor = null
    }

    private fun pushMedia(client: MediaNavigationTarget) {
        if (synchronized(lock) { attachedClient !== client }) return
        val converted = MediaToNowPlaying.convert(MediaSessionsState.nowPlaying)
        client.updateNowPlaying(converted.state, converted.artworkJpeg, converted.artworkKey)
    }

    private fun pushNavigation(client: MediaNavigationTarget) {
        if (synchronized(lock) { attachedClient !== client }) return
        val carWithCue = if (enableCarLifeHud) CarLifeHudState.current?.toRouteGuidance() else null
        client.updateRouteGuidance(carWithCue ?: NavigationGuidanceState.current)
    }

    private fun newDispatcher(name: String): ExecutorService =
        ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(1),
            { runnable -> Thread(runnable, name).apply { isDaemon = true } },
            ThreadPoolExecutor.DiscardOldestPolicy(),
        )

    private fun ExecutorService.executePush(
        kind: String,
        task: () -> Unit,
    ) {
        executeSafely {
            runCatching(task).onFailure { err ->
                log("NAV: ${kind}推送异常：${err.message}")
            }
        }
    }

    private fun ExecutorService.executeSafely(task: () -> Unit) {
        runCatching { execute(Runnable(task)) }
    }
}
