package com.mcarplay.app.iap2

/** CarPlay iAP2 `0x5001` playback status wire values. */
enum class PlaybackStatus(
    val wireValue: UByte,
) {
    STOPPED(0u),
    PLAYING(1u),
    PAUSED(2u),
    SEEK_FORWARD(3u),
    SEEK_BACKWARD(4u),
    ;

    companion object {
        fun fromWireValue(value: UByte): PlaybackStatus? = entries.firstOrNull { it.wireValue == value }
    }
}

/**
 * Media item attributes for `0x5001 NowPlayingUpdate` group 0.
 *
 * `null` means "do not send in this update", never encode `null` as empty string or `0`.
 */
data class NowPlayingMediaItem(
    val persistentId: ULong? = null,
    val title: String? = null,
    val mediaTypes: UInt? = null,
    val durationMs: UInt? = null,
    val album: String? = null,
    val trackNumber: UShort? = null,
    val trackCount: UShort? = null,
    val artist: String? = null,
    val albumArtist: String? = null,
    val genre: String? = null,
    val likeSupported: Boolean? = null,
    val banSupported: Boolean? = null,
    val liked: Boolean? = null,
    val banned: Boolean? = null,
    val residentOnDevice: Boolean? = null,
    val artworkTransferId: UByte? = null,
    val chapterCount: UShort? = null,
) {
    fun isEmpty(): Boolean =
        persistentId == null &&
            title == null &&
            mediaTypes == null &&
            durationMs == null &&
            album == null &&
            trackNumber == null &&
            trackCount == null &&
            artist == null &&
            albumArtist == null &&
            genre == null &&
            likeSupported == null &&
            banSupported == null &&
            liked == null &&
            banned == null &&
            residentOnDevice == null &&
            artworkTransferId == null &&
            chapterCount == null
}

/**
 * Playback attributes for `0x5001 NowPlayingUpdate` group 1.
 *
 * `null` means "do not send in this update".
 */
data class NowPlayingPlayback(
    val status: PlaybackStatus? = null,
    val elapsedMs: UInt? = null,
    val queueIndex: UInt? = null,
    val queueCount: UInt? = null,
    val queueChapterIndex: UInt? = null,
    val shuffleMode: UByte? = null,
    val repeatMode: UByte? = null,
    val appName: String? = null,
    val libraryUniqueId: ULong? = null,
    val radioAdvertisement: Boolean? = null,
    val radioStationName: String? = null,
    val playbackSpeedX100: UShort? = null,
    val canSetElapsedTime: Boolean? = null,
    val queueListAvailable: Boolean? = null,
    val queueListTransferId: UByte? = null,
    val appBundleId: String? = null,
    val queueListContentTransferStartIndex: UInt? = null,
) {
    fun isEmpty(): Boolean =
        status == null &&
            elapsedMs == null &&
            queueIndex == null &&
            queueCount == null &&
            queueChapterIndex == null &&
            shuffleMode == null &&
            repeatMode == null &&
            appName == null &&
            libraryUniqueId == null &&
            radioAdvertisement == null &&
            radioStationName == null &&
            playbackSpeedX100 == null &&
            canSetElapsedTime == null &&
            queueListAvailable == null &&
            queueListTransferId == null &&
            appBundleId == null &&
            queueListContentTransferStartIndex == null
}

/** Combined `0x5001 NowPlayingUpdate` payload state. */
data class NowPlayingState(
    val media: NowPlayingMediaItem? = null,
    val playback: NowPlayingPlayback? = null,
) {
    fun isEmpty(): Boolean = (media == null || media.isEmpty()) && (playback == null || playback.isEmpty())
}

/** Parsed `0x5000 StartNowPlayingUpdates` attribute masks. */
data class NowPlayingSubscription(
    val mediaAttributes: Set<Int>,
    val playbackAttributes: Set<Int>,
) {
    val isEmpty: Boolean get() = mediaAttributes.isEmpty() && playbackAttributes.isEmpty()
}

/** Parsed `0x5003 SetNowPlayingInformation` request from head unit. */
data class SetNowPlayingInformation(
    val elapsedMs: UInt? = null,
    val queueIndex: UInt? = null,
    val queueListContentTransferStartIndex: UInt? = null,
)
