package com.mcarplay.app.media

import android.media.session.PlaybackState
import android.os.SystemClock
import com.mcarplay.app.iap2.NowPlayingMediaItem
import com.mcarplay.app.iap2.NowPlayingPlayback
import com.mcarplay.app.iap2.NowPlayingState
import com.mcarplay.app.iap2.PlaybackStatus

/** Converts [MediaSessionsState.NowPlaying] into CarPlay iAP2 [NowPlayingState] and JPEG artwork. */
object MediaToNowPlaying {
    data class ConversionResult(
        val state: NowPlayingState?,
        val artworkJpeg: ByteArray? = null,
        val artworkKey: String? = null,
    )

    fun convert(
        source: MediaSessionsState.NowPlaying?,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
    ): ConversionResult {
        if (source == null) return ConversionResult(state = null)

        val status = mapPlaybackStatus(source)
        val durationMs =
            source.durationMs
                .takeIf { it > 0L }
                ?.coerceAtMost(UInt.MAX_VALUE.toLong())
                ?.toUInt()
        val elapsedMs =
            if (source.durationMs > 0L && source.positionMs >= 0L) {
                source.displayPositionAt(nowElapsedMs).coerceIn(0L, UInt.MAX_VALUE.toLong()).toUInt()
            } else if (source.positionMs >= 0L) {
                source.positionMs.coerceIn(0L, UInt.MAX_VALUE.toLong()).toUInt()
            } else {
                null
            }
        val speedX100 = (source.playbackSpeed * 100f).toInt().coerceIn(0, 0xFFFF).toUShort()
        val pid = persistentIdFor(source.pkg, source.title, source.artist, source.album)
        val validQueue =
            source.queueCount > 0 &&
                source.queueIndex >= 0 &&
                source.queueIndex < source.queueCount

        val mediaItem =
            NowPlayingMediaItem(
                persistentId = pid,
                title = source.title?.takeIf { it.isNotBlank() },
                durationMs = durationMs,
                album = source.album?.takeIf { it.isNotBlank() },
                trackNumber = source.trackNumber?.takeIf { it in 1L..0xFFFFL }?.toUShort(),
                trackCount = source.trackCount?.takeIf { it in 1L..0xFFFFL }?.toUShort(),
                artist = source.artist?.takeIf { it.isNotBlank() },
                albumArtist = source.albumArtist?.takeIf { it.isNotBlank() },
                genre = source.genre?.takeIf { it.isNotBlank() },
            ).takeUnless { it.isEmpty() }

        val playback =
            NowPlayingPlayback(
                status = status,
                elapsedMs = elapsedMs,
                queueIndex = source.queueIndex.takeIf { validQueue }?.toUInt(),
                queueCount = source.queueCount.takeIf { validQueue }?.toUInt(),
                appName = source.appName?.takeIf { it.isNotBlank() },
                playbackSpeedX100 = speedX100,
                canSetElapsedTime = source.canSetElapsedTime,
                appBundleId = source.pkg?.takeIf { it.isNotBlank() },
            )

        return ConversionResult(
            state = NowPlayingState(media = mediaItem, playback = playback),
            artworkJpeg = source.artJpeg,
            artworkKey = source.artKey,
        )
    }

    internal fun mapPlaybackStatus(source: MediaSessionsState.NowPlaying): PlaybackStatus =
        when (source.playbackStateCode) {
            PlaybackState.STATE_PLAYING -> PlaybackStatus.PLAYING
            PlaybackState.STATE_PAUSED -> PlaybackStatus.PAUSED
            PlaybackState.STATE_FAST_FORWARDING -> PlaybackStatus.SEEK_FORWARD
            PlaybackState.STATE_REWINDING -> PlaybackStatus.SEEK_BACKWARD
            PlaybackState.STATE_STOPPED -> PlaybackStatus.STOPPED
            PlaybackState.STATE_NONE -> if (source.playing) PlaybackStatus.PLAYING else PlaybackStatus.STOPPED
            else -> if (source.playing) PlaybackStatus.PLAYING else PlaybackStatus.PAUSED
        }

    /** Deterministic 64-bit FNV-1a identifier stable across updates of the same track. */
    internal fun persistentIdFor(
        pkg: String?,
        title: String?,
        artist: String?,
        album: String?,
    ): ULong {
        val raw = "${pkg.orEmpty()}|${title.orEmpty()}|${artist.orEmpty()}|${album.orEmpty()}"
        var hash = 0xCBF29CE484222325uL
        val prime = 0x100000001B3uL
        for (byte in raw.encodeToByteArray()) {
            hash = hash xor (byte.toUByte().toULong())
            hash *= prime
        }
        return if (hash == 0uL) 1uL else hash
    }
}
