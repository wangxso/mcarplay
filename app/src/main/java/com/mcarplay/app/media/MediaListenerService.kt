package com.mcarplay.app.media

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.KeyEvent
import com.mcarplay.app.carlife.CarWithNotificationProbe
import com.mcarplay.app.iap2.FileTransferSender
import java.io.ByteArrayOutputStream

/**
 * 通知监听服务：借通知使用权枚举系统活跃媒体会话，向应用提供「正在播放」状态
 * （歌名/歌手/播放中）。音乐卡片（仪表盘）据此渲染与控制；同一通知监听器也只读
 * 观察 CarWith 是否出现通知，用于区分入口阶段故障，不保存通知内容。
 *
 * **为什么必须有通知使用权**：`MediaSessionManager.getActiveSessions()` 在未授权时
 * 仍会返回会话（所以播放状态拿得到），但 `metadata` 恒为 null——表现为「播放状态在变、
 * 歌名歌手却始终为空」。这个组合最容易误判成解析 bug，实际是权限没给（2026-10-18 实测）。
 *
 * 授权路径：系统设置「通知使用权」，或 Shizuku（shell）执行
 * `cmd notification allow_listener <本组件>`（见 [NotificationAccess]）。
 */
class MediaListenerService : NotificationListenerService() {
    companion object {
        fun componentName(context: android.content.Context): ComponentName = ComponentName(context, MediaListenerService::class.java)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        // 已连上即代表系统认可本应用的通知使用权（此时 metadata 才会可读）。
        // 两个状态都置位：NotificationAccess 供「是否要再试授权」判断，
        // MediaSessionsState 供 UI 文案区分「没在播放」与「读不到信息」。
        NotificationAccess.markGranted()
        NotificationAccess.markConnected()
        MediaSessionsState.accessGranted = true
        CarWithNotificationProbe.onListenerConnected(runCatching { activeNotifications }.getOrNull())
        NavigationNotificationObserver.onListenerConnected(runCatching { activeNotifications }.getOrNull())
        try {
            manager.addOnActiveSessionsChangedListener(
                sessionListener,
                componentName(this),
            )
            MediaSessionsState.resyncHook = { mainHandler.post { refresh() } }
            MediaSessionsState.seekHook = { posMs -> mainHandler.post { seekActiveSession(posMs) } }
            update(manager.getActiveSessions(componentName(this)))
            mainHandler.post(periodicRefresh)
        } catch (_: SecurityException) {
            // 通知使用权被撤销：静默（授权后系统会重新绑定本服务）
            MediaSessionsState.accessGranted = false
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        MediaSessionsState.accessGranted = false
        MediaSessionsState.seekHook = null
        NotificationAccess.markDisconnected()
        CarWithNotificationProbe.onListenerDisconnected()
        NavigationNotificationObserver.onListenerDisconnected()
        // 必须清空：否则卡片会保留断开前的歌名/播放状态，出现「正在播放 + 未在播放」
        // 甚至「正在播放 + 无法读取播放信息」的自相矛盾显示（2026-10-19 实测：
        // 重装后监听器未被系统绑定，卡片长时间停在旧状态）。
        MediaSessionsState.publish(null)
        displayedSessionToken = null
        watched.clear()
        queueKey = null
    }

    override fun onNotificationPosted(notification: StatusBarNotification?) {
        super.onNotificationPosted(notification)
        CarWithNotificationProbe.onNotificationPosted(notification)
        NavigationNotificationObserver.onNotificationPosted(notification)
    }

    override fun onNotificationRemoved(notification: StatusBarNotification?) {
        super.onNotificationRemoved(notification)
        CarWithNotificationProbe.onNotificationRemoved(notification)
        NavigationNotificationObserver.onNotificationRemoved(notification)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(periodicRefresh)
        runCatching { manager.removeOnActiveSessionsChangedListener(sessionListener) }
        MediaSessionsState.seekHook = null
        CarWithNotificationProbe.onListenerDisconnected()
        NavigationNotificationObserver.onListenerDisconnected()
        MediaSessionsState.publish(null)
        displayedSessionToken = null
        queueKey = null
        super.onDestroy()
    }

    private val manager by lazy {
        getSystemService(android.content.Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
    }

    private val sessionListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            update(controllers ?: emptyList())
        }

    /** 已注册播放回调的会话（避免重复注册）。 */
    private val watched = HashSet<android.media.session.MediaSession.Token>()
    private var displayedSessionToken: android.media.session.MediaSession.Token? = null

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private var queueKey: Pair<MediaSession.Token, Long>? = null
    private var queueIndex = -1
    private var queueCount = 0

    // Read the active position once per change, off the UI and link threads. Never retain queue items.
    private fun refreshQueue(
        controller: MediaController,
        activeId: Long,
    ) {
        val key = controller.sessionToken to activeId
        if (key == queueKey) return
        queueKey = key
        queueIndex = -1
        queueCount = 0
        if (activeId == MediaSession.QueueItem.UNKNOWN_ID.toLong()) return
        artExecutor.execute {
            val position =
                runCatching {
                    val items = controller.queue ?: return@execute
                    val index = items.indices.singleOrNull { items[it].queueId == activeId } ?: return@execute
                    index to items.size
                }.getOrNull() ?: return@execute
            mainHandler.post {
                if (queueKey === key && MediaSessionsState.accessGranted) {
                    queueIndex = position.first
                    queueCount = position.second
                    refresh()
                }
            }
        }
    }

    /** 兜底轮询：部分播放器不触发回调/回调丢失时保证卡片信息更新。 */
    private val periodicRefresh =
        object : Runnable {
            override fun run() {
                refresh()
                mainHandler.postDelayed(this, 1_000)
            }
        }

    /** 上次封面提取键（会话+歌名+封面 uri）——getBitmap 每次反序列化，1s 轮询不能重复做。 */
    private var lastArtKey: String? = null

    /** 封面位图缓存（键不变时复用同一实例，保证 NowPlaying 的 equals 判稳）。 */
    private var cachedArt: android.graphics.Bitmap? = null

    /** 封面 JPEG 字节缓存（后台压缩，不阻塞主线程/音视频线程）。 */
    @Volatile
    private var cachedArtJpegKey: String? = null

    @Volatile
    private var cachedArtJpeg: ByteArray? = null

    /** 应用显示名称缓存（按包名缓存，避免每次轮询查询 PackageManager）。 */
    private val appLabelCache = HashMap<String, String>()

    /** 上次「键匹配但封面为空」的时刻：切歌瞬间 metadata 常不完整（歌名先到、
     *  封面字段滞后），空结果只保持 2 秒，之后重试直到封面就绪。 */
    private var artEmptyAt = 0L

    /** 封面 uri 解码专用单线程（串行；主线程不能做 IO/解码）。 */
    private val artExecutor =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "media-art").apply { isDaemon = true }
        }

    private fun update(controllers: List<android.media.session.MediaController>) {
        controllers.forEach { controller ->
            if (watched.add(controller.sessionToken)) {
                controller.registerCallback(
                    object : android.media.session.MediaController.Callback() {
                        override fun onPlaybackStateChanged(state: PlaybackState?) {
                            refresh()
                        }

                        override fun onMetadataChanged(metadata: MediaMetadata?) {
                            refresh()
                        }

                        override fun onQueueChanged(queue: MutableList<MediaSession.QueueItem>?) {
                            if (queueKey?.first == controller.sessionToken) {
                                queueKey = null
                                refresh()
                            }
                        }
                    },
                    android.os.Handler(android.os.Looper.getMainLooper()),
                )
            }
        }
        refresh()
    }

    /** 从活跃会话提取正在播放态：优先 PLAYING 的会话，否则保留第一个有元数据的。 */
    private fun refresh() {
        val controllers =
            try {
                manager.getActiveSessions(componentName(this))
            } catch (_: SecurityException) {
                emptyList()
            }
        val picked =
            selectNowPlayingSession(
                sessions = controllers,
                isPlaying = { it.playbackState?.state == PlaybackState.STATE_PLAYING },
                hasMetadata = { it.metadata != null },
            )
        displayedSessionToken = picked?.sessionToken
        val now =
            picked?.let { controller ->
                val meta = controller.metadata
                val state = controller.playbackState
                val playbackStateCode = state?.state ?: PlaybackState.STATE_NONE
                val playing = playbackStateCode == PlaybackState.STATE_PLAYING
                refreshQueue(controller, state?.activeQueueItemId ?: MediaSession.QueueItem.UNKNOWN_ID.toLong())
                val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
                val packageName = controller.packageName
                val positionMs = state?.position ?: PlaybackState.PLAYBACK_POSITION_UNKNOWN
                val playbackSpeed = if (playing) (state?.playbackSpeed ?: 1f) else 0f
                val durationMs = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
                val canSetElapsed = ((state?.actions ?: 0L) and PlaybackState.ACTION_SEEK_TO) != 0L
                val artUri =
                    meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
                        ?: meta?.getString(MediaMetadata.METADATA_KEY_ART_URI)
                val artKey = "${controller.sessionToken}/$title/$artUri"
                val artBitmap = artFor(controller, meta, title)
                val artJpeg = cachedArtJpeg.takeIf { cachedArtJpegKey == artKey }
                val sampledAtMs = android.os.SystemClock.elapsedRealtime()
                val previousAnchor =
                    MediaSessionsState.nowPlaying
                        ?.takeIf {
                            it.pkg == packageName &&
                                it.title == title &&
                                it.durationMs == durationMs &&
                                it.positionMs == positionMs &&
                                it.playing == playing &&
                                it.playbackSpeed == playbackSpeed
                        }?.anchoredAtMs
                MediaSessionsState.NowPlaying(
                    title = title,
                    artist =
                        meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
                    playing = playing,
                    art = artBitmap,
                    pkg = packageName,
                    positionMs = positionMs,
                    playbackSpeed = playbackSpeed,
                    durationMs = durationMs,
                    anchoredAtMs = playbackPositionAnchor(state?.lastPositionUpdateTime, sampledAtMs, previousAnchor),
                    album = meta?.getString(MediaMetadata.METADATA_KEY_ALBUM),
                    albumArtist = meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
                    genre = meta?.getString(MediaMetadata.METADATA_KEY_GENRE),
                    trackNumber = meta?.getLong(MediaMetadata.METADATA_KEY_TRACK_NUMBER)?.takeIf { it > 0L },
                    trackCount = meta?.getLong(MediaMetadata.METADATA_KEY_NUM_TRACKS)?.takeIf { it > 0L },
                    appName = appLabelFor(packageName),
                    canSetElapsedTime = canSetElapsed,
                    playbackStateCode = playbackStateCode,
                    artKey = artKey,
                    artJpeg = artJpeg,
                    queueIndex = queueIndex,
                    queueCount = queueCount,
                )
            }
        if (now == null) queueKey = null
        MediaSessionsState.publish(now)
    }

    private fun seekActiveSession(positionMs: Long) {
        val controllers =
            try {
                manager.getActiveSessions(componentName(this))
            } catch (_: SecurityException) {
                emptyList()
            }
        val currentToken = displayedSessionToken
        val picked =
            selectNowPlayingSession(
                sessions = controllers,
                isPlaying = { it.playbackState?.state == PlaybackState.STATE_PLAYING },
                hasMetadata = { it.metadata != null },
                isPreferred = { currentToken != null && it.sessionToken == currentToken },
            )
        picked?.let { controller ->
            runCatching { controller.transportControls.seekTo(positionMs.coerceAtLeast(0L)) }
            refresh()
        }
    }

    private fun appLabelFor(packageName: String?): String? {
        if (packageName.isNullOrBlank()) return null
        return appLabelCache.getOrPut(packageName) {
            runCatching {
                val info = packageManager.getApplicationInfo(packageName, 0)
                packageManager.getApplicationLabel(info).toString()
            }.getOrDefault(packageName)
        }
    }

    /**
     * 封面提取（带缓存）：仅「会话+歌名+封面 uri」变化时重新提取——位图键直接从
     * metadata 取；uri 型封面（content:// 等）经后台线程解码，完成前先给无封面态。
     */
    private fun artFor(
        controller: android.media.session.MediaController,
        meta: MediaMetadata?,
        title: String?,
    ): android.graphics.Bitmap? {
        val artUri =
            meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
                ?: meta?.getString(MediaMetadata.METADATA_KEY_ART_URI)
        val key = "${controller.sessionToken}/$title/$artUri"
        val now = android.os.SystemClock.elapsedRealtime()
        if (key == lastArtKey) {
            if (cachedArt != null) return cachedArt
            // 键没变但封面为空：2 秒内不重试（getBitmap 有成本），超后重提取——
            // app 在切歌后补封面（bitmap 键从无到有）靠这条路兜住
            if (now - artEmptyAt < 2_000) return null
        }
        lastArtKey = key
        cachedArt = null
        cachedArtJpeg = null
        cachedArtJpegKey = null
        val direct =
            meta
                ?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
        if (direct != null) {
            val scaled = scaleArt(direct)
            cachedArt = scaled
            artExecutor.execute {
                val jpeg = encodeJpeg(scaled)
                if (jpeg != null && key == lastArtKey) {
                    cachedArtJpeg = jpeg
                    cachedArtJpegKey = key
                    mainHandler.post { refresh() }
                }
            }
            return cachedArt
        }
        artEmptyAt = now
        if (artUri != null) {
            // 解码与 JPEG 压缩在专用线程；就绪后通知主线程刷新快照
            artExecutor.execute {
                val bmp =
                    runCatching {
                        val input =
                            if (artUri.startsWith("http")) {
                                java.net.URL(artUri).openStream()
                            } else {
                                contentResolver.openInputStream(android.net.Uri.parse(artUri))
                            }
                        input?.use { android.graphics.BitmapFactory.decodeStream(it) }
                    }.getOrNull()
                if (bmp != null && key == lastArtKey) {
                    val scaled = scaleArt(bmp)
                    val jpeg = encodeJpeg(scaled)
                    if (key == lastArtKey) {
                        cachedArt = scaled
                        cachedArtJpeg = jpeg
                        cachedArtJpegKey = key
                        mainHandler.post { refresh() }
                    }
                }
            }
        }
        return null
    }

    private fun encodeJpeg(bitmap: android.graphics.Bitmap): ByteArray? =
        runCatching {
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, out)) return null
            val bytes = out.toByteArray()
            if (bytes.size in 4..FileTransferSender.MAX_FILE_BYTES) bytes else null
        }.getOrNull()

    /** 封面缩到 ≤512px（卡片显示 ~120dp，控制内存）。 */
    private fun scaleArt(src: android.graphics.Bitmap): android.graphics.Bitmap {
        val maxSide = maxOf(src.width, src.height)
        if (maxSide <= 512) return src
        val sample =
            generateSequence(1) { it * 2 }.first { maxSide / it <= 512 }
        return android.graphics.Bitmap
            .createScaledBitmap(src, src.width / sample, src.height / sample, true)
    }
}

/** Selects the active Now Playing controller using a single shared priority order across metadata display and seek. */
internal fun <T> selectNowPlayingSession(
    sessions: List<T>,
    isPlaying: (T) -> Boolean,
    hasMetadata: (T) -> Boolean,
    isPreferred: (T) -> Boolean = { false },
): T? =
    sessions.firstOrNull(isPreferred)
        ?: sessions.firstOrNull(isPlaying)
        ?: sessions.firstOrNull(hasMetadata)

/** Reuse the local anchor for an unchanged sample from players that do not report a monotonic timestamp. */
internal fun playbackPositionAnchor(
    playerUpdateTimeMs: Long?,
    sampledAtMs: Long,
    previousAnchorMs: Long?,
): Long =
    playerUpdateTimeMs?.takeIf { it in 1..sampledAtMs }
        ?: previousAnchorMs?.takeIf { it in 1..sampledAtMs }
        ?: sampledAtMs

/** 全局「正在播放」状态（本进程内共享）。 */
internal enum class PlayerResumeStatus { PLAY_SENT, NO_SESSION, NOT_READY, NO_ACCESS }

/** [MediaSessionsState.controlCurrentPlayer] 解析后的目标传输控制动作。 */
internal enum class MediaControlAction {
    PLAY,
    PAUSE,
    TOGGLE_PLAY_PAUSE,
    SKIP_TO_NEXT,
    SKIP_TO_PREVIOUS,
    STOP,
}

/**
 * 根据目标媒体按键、当前播放态及播放器声明的 `PlaybackState.actions` 掩码决定控制动作。
 *
 * - 兼容仅声明 [PlaybackState.ACTION_PLAY_PAUSE] 而未单独声明 PLAY/PAUSE 的播放器；
 * - 兼容 `actions == 0L`（部分音频应用未填写支持动作掩码）的播放器，直接放行控制尝试；
 * - 不接受当前按键或按键不支持时返回 `null`，交由上层退回系统 `AudioManager.dispatchMediaKeyEvent`。
 */
internal fun selectMediaControlAction(
    keyCode: Int,
    isPlaying: Boolean,
    actions: Long,
): MediaControlAction? =
    when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_PLAY -> {
            if (actions == 0L || (actions and (PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE)) != 0L) {
                MediaControlAction.PLAY
            } else {
                null
            }
        }

        KeyEvent.KEYCODE_MEDIA_PAUSE -> {
            if (actions == 0L || (actions and (PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE)) != 0L) {
                MediaControlAction.PAUSE
            } else {
                null
            }
        }

        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
            val canToggle = actions == 0L || (actions and PlaybackState.ACTION_PLAY_PAUSE) != 0L
            if (isPlaying) {
                when {
                    actions == 0L || (actions and PlaybackState.ACTION_PAUSE) != 0L -> MediaControlAction.PAUSE
                    canToggle -> MediaControlAction.TOGGLE_PLAY_PAUSE
                    else -> null
                }
            } else {
                when {
                    actions == 0L || (actions and PlaybackState.ACTION_PLAY) != 0L -> MediaControlAction.PLAY
                    canToggle -> MediaControlAction.TOGGLE_PLAY_PAUSE
                    else -> null
                }
            }
        }

        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
            if (actions == 0L || (actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS) != 0L) {
                MediaControlAction.SKIP_TO_PREVIOUS
            } else {
                null
            }
        }

        KeyEvent.KEYCODE_MEDIA_NEXT -> {
            if (actions == 0L || (actions and PlaybackState.ACTION_SKIP_TO_NEXT) != 0L) {
                MediaControlAction.SKIP_TO_NEXT
            } else {
                null
            }
        }

        KeyEvent.KEYCODE_MEDIA_STOP -> {
            if (actions == 0L || (actions and PlaybackState.ACTION_STOP) != 0L) {
                MediaControlAction.STOP
            } else if ((actions and (PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE)) != 0L) {
                MediaControlAction.PAUSE
            } else {
                null
            }
        }

        else -> null
    }

object MediaSessionsState {
    /** 日志出口（界面启动时接到主界面日志）。 */
    @Volatile
    var logSink: ((String) -> Unit)? = null

    data class NowPlaying(
        val title: String?,
        val artist: String?,
        val playing: Boolean,
        val art: android.graphics.Bitmap? = null,
        /** 媒体会话所属应用（点击封面拉回正在播放的应用）。 */
        val pkg: String? = null,
        /** 采样时刻的播放位置（ms）。 */
        val positionMs: Long = 0L,
        /** 播放速度（暂停时 0——不外推）。 */
        val playbackSpeed: Float = 1f,
        val durationMs: Long = 0L,
        /** 位置采样的 SystemClock.elapsedRealtime 锚点。 */
        val anchoredAtMs: Long = 0L,
        val album: String? = null,
        val albumArtist: String? = null,
        val genre: String? = null,
        val trackNumber: Long? = null,
        val trackCount: Long? = null,
        val appName: String? = null,
        val canSetElapsedTime: Boolean = false,
        val playbackStateCode: Int = PlaybackState.STATE_NONE,
        val artKey: String? = null,
        val artJpeg: ByteArray? = null,
        val queueIndex: Int = -1,
        val queueCount: Int = 0,
    ) {
        /** 渲染时刻的推算播放位置（播放中按速度外推，钳制在时长内）。 */
        fun displayPositionAt(elapsedRealtimeMs: Long): Long {
            if (durationMs <= 0 || positionMs < 0) return 0
            val base =
                if (playing && anchoredAtMs > 0) {
                    positionMs + ((elapsedRealtimeMs - anchoredAtMs).coerceAtLeast(0) * playbackSpeed).toLong()
                } else {
                    positionMs
                }
            return base.coerceIn(0, durationMs)
        }
    }

    @Volatile
    var nowPlaying: NowPlaying? = null
        private set

    /**
     * 通知使用权是否已授予。
     *
     * **未授权时 `metadata` 恒为 null**（会话本身仍可见、播放状态照常变化），
     * 卡片必须据此区分「真的没在播放」与「有播放但读不到信息」，
     * 否则文案会误导成「媒体信息未连接」。
     */
    @Volatile
    var accessGranted: Boolean = false

    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun publish(value: NowPlaying?) {
        val old = nowPlaying
        nowPlaying = value
        // 曲目和播放状态进入日志。Seek 也刷新界面，但不重复记录正在播放的曲目。
        val contentChanged =
            old?.title != value?.title ||
                old?.artist != value?.artist ||
                old?.playing != value?.playing ||
                old?.art !== value?.art
        if (contentChanged) {
            logSink?.invoke(
                "MEDIA: " + (
                    value?.let { "${it.title ?: "?"} - ${it.artist ?: "?"} playing=${it.playing}" }
                        ?: "无活跃会话"
                ),
            )
        }
        val progressChanged =
            old?.pkg != value?.pkg ||
                old?.positionMs != value?.positionMs ||
                old?.anchoredAtMs != value?.anchoredAtMs ||
                old?.playbackSpeed != value?.playbackSpeed ||
                old?.durationMs != value?.durationMs ||
                old?.album != value?.album ||
                old?.albumArtist != value?.albumArtist ||
                old?.genre != value?.genre ||
                old?.trackNumber != value?.trackNumber ||
                old?.trackCount != value?.trackCount ||
                old?.appName != value?.appName ||
                old?.canSetElapsedTime != value?.canSetElapsedTime ||
                old?.playbackStateCode != value?.playbackStateCode ||
                old?.artKey != value?.artKey ||
                old?.artJpeg !== value?.artJpeg
        if (!contentChanged && !progressChanged) return
        listeners.forEach { runCatching { it() } }
    }

    /** 重同步钩子（服务连接时安装）：UI 乐观更新后调用以拉取真实状态。 */
    @Volatile
    var resyncHook: (() -> Unit)? = null

    /** 进度跳转钩子（车机 0x5003 SetNowPlayingInformation 触发）。 */
    @Volatile
    var seekHook: ((Long) -> Unit)? = null

    fun requestResync() {
        resyncHook?.invoke()
    }

    fun requestSeek(positionMs: Long) {
        seekHook?.invoke(positionMs)
    }

    /**
     * A dashboard cold start must target the saved player's package, never a different active
     * session. Permission failures are distinct from a player that still needs to be opened.
     */
    internal fun tryResumePlayer(
        context: Context,
        playerPackage: String,
        isActive: () -> Boolean,
    ): PlayerResumeStatus {
        if (!isActive()) return PlayerResumeStatus.NOT_READY
        return try {
            val manager = context.getSystemService(MediaSessionManager::class.java) ?: return PlayerResumeStatus.NO_ACCESS
            val controllers =
                manager
                    .getActiveSessions(MediaListenerService.componentName(context))
                    .filter { it.packageName == playerPackage }
            if (controllers.isEmpty()) return PlayerResumeStatus.NO_SESSION
            val states = controllers.map { it to it.playbackState }
            if (states.any { (_, state) -> state?.state == PlaybackState.STATE_PLAYING || state?.state == PlaybackState.STATE_BUFFERING }) {
                return PlayerResumeStatus.PLAY_SENT
            }
            val controller =
                states
                    .firstOrNull { (_, state) ->
                        state != null && state.actions and (PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE) != 0L
                    }?.first ?: return PlayerResumeStatus.NOT_READY
            if (!isActive()) return PlayerResumeStatus.NOT_READY
            controller.transportControls.play()
            PlayerResumeStatus.PLAY_SENT
        } catch (_: SecurityException) {
            PlayerResumeStatus.NO_ACCESS
        } catch (_: RuntimeException) {
            PlayerResumeStatus.NOT_READY
        }
    }

    /**
     * 向当前活跃媒体会话直接下发播放控制；优先命中 [nowPlaying] 对应包名，
     * 并在同一包名存在多个 Controller 时优先选择正在播放/缓冲的会话。
     *
     * `nowPlaying` 尚未同步或对应 Controller 暂时不可见时，回退到其他活跃会话；
     * 这是车机媒体键直控路径的既定行为，避免元数据滞后时整个按键失效。
     */
    internal fun controlCurrentPlayer(
        context: Context,
        keyCode: Int,
    ): Boolean {
        val targetPackage = nowPlaying?.pkg
        return runCatching {
            val sessions = context.getSystemService(MediaSessionManager::class.java) ?: return false
            val active = sessions.getActiveSessions(MediaListenerService.componentName(context))
            if (active.isEmpty()) return false
            val pkgMatches = if (targetPackage != null) active.filter { it.packageName == targetPackage } else emptyList()
            val pool = if (pkgMatches.isNotEmpty()) pkgMatches else active
            val controller =
                pool.firstOrNull {
                    val state = it.playbackState?.state
                    state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING
                } ?: pool.firstOrNull()
                    ?: return false
            val playbackState = controller.playbackState
            val isPlaying =
                playbackState?.state == PlaybackState.STATE_PLAYING ||
                    playbackState?.state == PlaybackState.STATE_BUFFERING
            val actions = playbackState?.actions ?: 0L
            val action = selectMediaControlAction(keyCode, isPlaying = isPlaying, actions = actions) ?: return false
            val controls = controller.transportControls
            when (action) {
                MediaControlAction.PLAY -> controls.play()
                MediaControlAction.PAUSE -> controls.pause()
                MediaControlAction.TOGGLE_PLAY_PAUSE -> {
                    val now = SystemClock.uptimeMillis()
                    controller.dispatchMediaButtonEvent(
                        KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0),
                    )
                    controller.dispatchMediaButtonEvent(
                        KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0),
                    )
                }
                MediaControlAction.SKIP_TO_PREVIOUS -> controls.skipToPrevious()
                MediaControlAction.SKIP_TO_NEXT -> controls.skipToNext()
                MediaControlAction.STOP -> controls.stop()
            }
            logSink?.invoke("MEDIA: 车机音乐卡片指令 key=$keyCode action=${action.name} → ${controller.packageName}")
            true
        }.getOrDefault(false)
    }
}
