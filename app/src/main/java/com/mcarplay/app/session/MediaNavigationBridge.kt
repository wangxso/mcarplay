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
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ScheduledExecutorService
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
    private val hudRefreshIntervalMillis: Long = HUD_REFRESH_INTERVAL_MILLIS,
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
    private var hudRefresh: ScheduledExecutorService? = null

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
            val navDispatcher = newDispatcher("media-nav-nav", navRejectedExecutionHandler)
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
                val refresh =
                    Executors.newSingleThreadScheduledExecutor { runnable ->
                        Thread(runnable, "media-nav-hud-refresh").apply { isDaemon = true }
                    }
                hudRefresh = refresh
                refresh.scheduleWithFixedDelay(
                    { navDispatcher.executePush("导航刷新", refresh = true) { refreshCarLifeHud(client) } },
                    hudRefreshIntervalMillis,
                    hudRefreshIntervalMillis,
                    TimeUnit.MILLISECONDS,
                )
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
        hudRefresh?.shutdownNow()
        hudRefresh = null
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

    /**
     * CarWith 结构化导航只在转向或距离变化时产生新事件；接收端若会过期静止状态，
     * 由 #235 的导航快照补发当前路线，不新增第二套发布器，也不在清空后继续刷新。
     */
    private fun refreshCarLifeHud(client: MediaNavigationTarget) {
        if (!enableCarLifeHud) return
        if (synchronized(lock) { attachedClient !== client }) return
        if (CarLifeHudState.current == null) return
        client.refreshRouteGuidance()
    }

    private fun newDispatcher(
        name: String,
        rejectedExecutionHandler: RejectedExecutionHandler = ThreadPoolExecutor.DiscardOldestPolicy(),
    ): ExecutorService =
        ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(1),
            { runnable -> Thread(runnable, name).apply { isDaemon = true } },
            rejectedExecutionHandler,
        )

    private fun ExecutorService.executePush(
        kind: String,
        refresh: Boolean = false,
        task: () -> Unit,
    ) {
        executeSafely(refresh) {
            runCatching(task).onFailure { err ->
                log("NAV: ${kind}推送异常：${err.message}")
            }
        }
    }

    private fun ExecutorService.executeSafely(
        refresh: Boolean,
        task: () -> Unit,
    ) {
        val runnable = Runnable(task)
        runCatching { execute(if (refresh) HudRefreshTask(runnable) else runnable) }
    }

    /**
     * 心跳刷新只追加快照，不能把排队中的导航更新挤出单元素队列；
     * 队列被导航更新占满时直接丢弃本次刷新，下一次刷新仍会按当前状态对账。
     */
    private class HudRefreshTask(
        private val task: Runnable,
    ) : Runnable {
        override fun run() = task.run()
    }

    private companion object {
        const val HUD_REFRESH_INTERVAL_MILLIS = 4_000L

        val navRejectedExecutionHandler =
            object : RejectedExecutionHandler {
                private val discardOldest = ThreadPoolExecutor.DiscardOldestPolicy()

                override fun rejectedExecution(
                    runnable: Runnable,
                    executor: ThreadPoolExecutor,
                ) {
                    if (runnable is HudRefreshTask) return
                    discardOldest.rejectedExecution(runnable, executor)
                }
            }
    }
}
