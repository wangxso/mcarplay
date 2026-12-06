package com.mcarplay.app.iap2

/**
 * CSM TLV codec, subscription filter, and incremental diffing for CarPlay iAP2
 * `0x5000 StartNowPlayingUpdates`, `0x5001 NowPlayingUpdate`, and `0x5003 SetNowPlayingInformation`.
 */
object NowPlayingCodec {
    const val GROUP_MEDIA_ITEM = 0
    const val GROUP_PLAYBACK = 1

    // Group 0: MediaItemAttributes
    const val MEDIA_PERSISTENT_ID = 0
    const val MEDIA_TITLE = 1
    const val MEDIA_TYPES = 2
    const val MEDIA_DURATION_MS = 4
    const val MEDIA_ALBUM = 6
    const val MEDIA_TRACK_NUMBER = 7
    const val MEDIA_TRACK_COUNT = 8
    const val MEDIA_ARTIST = 12
    const val MEDIA_ALBUM_ARTIST = 14
    const val MEDIA_GENRE = 16
    const val MEDIA_LIKE_SUPPORTED = 21
    const val MEDIA_BAN_SUPPORTED = 22
    const val MEDIA_LIKED = 23
    const val MEDIA_BANNED = 24
    const val MEDIA_RESIDENT_ON_DEVICE = 25
    const val MEDIA_ARTWORK_TRANSFER_ID = 26
    const val MEDIA_CHAPTER_COUNT = 27

    // Group 1: PlaybackAttributes
    const val PLAYBACK_STATUS = 0
    const val PLAYBACK_ELAPSED_MS = 1
    const val PLAYBACK_QUEUE_INDEX = 2
    const val PLAYBACK_QUEUE_COUNT = 3
    const val PLAYBACK_QUEUE_CHAPTER_INDEX = 4
    const val PLAYBACK_SHUFFLE_MODE = 5
    const val PLAYBACK_REPEAT_MODE = 6
    const val PLAYBACK_APP_NAME = 7
    const val PLAYBACK_LIBRARY_UNIQUE_ID = 8
    const val PLAYBACK_RADIO_ADVERTISEMENT = 9
    const val PLAYBACK_RADIO_STATION_NAME = 10
    const val PLAYBACK_SPEED_X100 = 12
    const val PLAYBACK_CAN_SET_ELAPSED_TIME = 13
    const val PLAYBACK_QUEUE_LIST_AVAILABLE = 14
    const val PLAYBACK_QUEUE_LIST_TRANSFER_ID = 15
    const val PLAYBACK_APP_BUNDLE_ID = 16
    const val PLAYBACK_QUEUE_LIST_START_INDEX = 17

    // 0x5003 SetNowPlayingInformation
    const val SET_INFO_ELAPSED_MS = 0
    const val SET_INFO_QUEUE_INDEX = 1
    const val SET_INFO_QUEUE_LIST_START_INDEX = 2

    fun parseStartNowPlayingUpdates(body: ByteArray): NowPlayingSubscription? {
        val topParams = Iap2Csm.parseParamsStrict(body) ?: return null
        val mediaAttrs = LinkedHashSet<Int>()
        val playbackAttrs = LinkedHashSet<Int>()
        for (param in topParams) {
            when (param.id) {
                GROUP_MEDIA_ITEM -> {
                    val children = Iap2Csm.parseParamsStrict(param.value) ?: return null
                    children.forEach { mediaAttrs += it.id }
                }

                GROUP_PLAYBACK -> {
                    val children = Iap2Csm.parseParamsStrict(param.value) ?: return null
                    children.forEach { playbackAttrs += it.id }
                }
            }
        }
        return NowPlayingSubscription(mediaAttrs, playbackAttrs)
    }

    fun parseSetNowPlayingInformation(body: ByteArray): SetNowPlayingInformation? {
        val params = Iap2Csm.parseParamsStrict(body) ?: return null
        var elapsedMs: UInt? = null
        var queueIndex: UInt? = null
        var queueListStartIndex: UInt? = null
        for (param in params) {
            when (param.id) {
                SET_INFO_ELAPSED_MS -> {
                    val value = param.asU32() ?: return null
                    elapsedMs = value.toUInt()
                }

                SET_INFO_QUEUE_INDEX -> {
                    val value = param.asU32() ?: return null
                    queueIndex = value.toUInt()
                }

                SET_INFO_QUEUE_LIST_START_INDEX -> {
                    val value = param.asU32() ?: return null
                    queueListStartIndex = value.toUInt()
                }
            }
        }
        return SetNowPlayingInformation(
            elapsedMs = elapsedMs,
            queueIndex = queueIndex,
            queueListContentTransferStartIndex = queueListStartIndex,
        )
    }

    /** Retains only fields requested by [subscription]. Empty/null subscription keeps all non-null fields. */
    fun filter(
        state: NowPlayingState,
        subscription: NowPlayingSubscription?,
    ): NowPlayingState {
        if (subscription == null || subscription.isEmpty) {
            return NowPlayingState(
                media = state.media?.takeUnless { it.isEmpty() },
                playback = state.playback?.takeUnless { it.isEmpty() },
            )
        }
        val mediaMask = subscription.mediaAttributes
        val filteredMedia =
            if (mediaMask.isEmpty()) {
                null
            } else {
                state.media?.let { item ->
                    NowPlayingMediaItem(
                        persistentId = item.persistentId.takeIf { MEDIA_PERSISTENT_ID in mediaMask },
                        title = item.title.takeIf { MEDIA_TITLE in mediaMask },
                        mediaTypes = item.mediaTypes.takeIf { MEDIA_TYPES in mediaMask },
                        durationMs = item.durationMs.takeIf { MEDIA_DURATION_MS in mediaMask },
                        album = item.album.takeIf { MEDIA_ALBUM in mediaMask },
                        trackNumber = item.trackNumber.takeIf { MEDIA_TRACK_NUMBER in mediaMask },
                        trackCount = item.trackCount.takeIf { MEDIA_TRACK_COUNT in mediaMask },
                        artist = item.artist.takeIf { MEDIA_ARTIST in mediaMask },
                        albumArtist = item.albumArtist.takeIf { MEDIA_ALBUM_ARTIST in mediaMask },
                        genre = item.genre.takeIf { MEDIA_GENRE in mediaMask },
                        likeSupported = item.likeSupported.takeIf { MEDIA_LIKE_SUPPORTED in mediaMask },
                        banSupported = item.banSupported.takeIf { MEDIA_BAN_SUPPORTED in mediaMask },
                        liked = item.liked.takeIf { MEDIA_LIKED in mediaMask },
                        banned = item.banned.takeIf { MEDIA_BANNED in mediaMask },
                        residentOnDevice = item.residentOnDevice.takeIf { MEDIA_RESIDENT_ON_DEVICE in mediaMask },
                        artworkTransferId = item.artworkTransferId.takeIf { MEDIA_ARTWORK_TRANSFER_ID in mediaMask },
                        chapterCount = item.chapterCount.takeIf { MEDIA_CHAPTER_COUNT in mediaMask },
                    ).takeUnless { it.isEmpty() }
                }
            }
        val pbMask = subscription.playbackAttributes
        val filteredPlayback =
            if (pbMask.isEmpty()) {
                null
            } else {
                state.playback?.let { pb ->
                    NowPlayingPlayback(
                        status = pb.status.takeIf { PLAYBACK_STATUS in pbMask },
                        elapsedMs = pb.elapsedMs.takeIf { PLAYBACK_ELAPSED_MS in pbMask },
                        queueIndex = pb.queueIndex.takeIf { PLAYBACK_QUEUE_INDEX in pbMask },
                        queueCount = pb.queueCount.takeIf { PLAYBACK_QUEUE_COUNT in pbMask },
                        queueChapterIndex = pb.queueChapterIndex.takeIf { PLAYBACK_QUEUE_CHAPTER_INDEX in pbMask },
                        shuffleMode = pb.shuffleMode.takeIf { PLAYBACK_SHUFFLE_MODE in pbMask },
                        repeatMode = pb.repeatMode.takeIf { PLAYBACK_REPEAT_MODE in pbMask },
                        appName = pb.appName.takeIf { PLAYBACK_APP_NAME in pbMask },
                        libraryUniqueId = pb.libraryUniqueId.takeIf { PLAYBACK_LIBRARY_UNIQUE_ID in pbMask },
                        radioAdvertisement = pb.radioAdvertisement.takeIf { PLAYBACK_RADIO_ADVERTISEMENT in pbMask },
                        radioStationName = pb.radioStationName.takeIf { PLAYBACK_RADIO_STATION_NAME in pbMask },
                        playbackSpeedX100 = pb.playbackSpeedX100.takeIf { PLAYBACK_SPEED_X100 in pbMask },
                        canSetElapsedTime = pb.canSetElapsedTime.takeIf { PLAYBACK_CAN_SET_ELAPSED_TIME in pbMask },
                        queueListAvailable = pb.queueListAvailable.takeIf { PLAYBACK_QUEUE_LIST_AVAILABLE in pbMask },
                        queueListTransferId = pb.queueListTransferId.takeIf { PLAYBACK_QUEUE_LIST_TRANSFER_ID in pbMask },
                        appBundleId = pb.appBundleId.takeIf { PLAYBACK_APP_BUNDLE_ID in pbMask },
                        queueListContentTransferStartIndex =
                            pb.queueListContentTransferStartIndex.takeIf { PLAYBACK_QUEUE_LIST_START_INDEX in pbMask },
                    ).takeUnless { it.isEmpty() }
                }
            }
        return NowPlayingState(media = filteredMedia, playback = filteredPlayback)
    }

    /** Computes an incremental `0x5001` update relative to [previous], or `null` if nothing changed. */
    fun diff(
        previous: NowPlayingState?,
        current: NowPlayingState,
        subscription: NowPlayingSubscription? = null,
    ): NowPlayingState? {
        val filtered = filter(current, subscription)
        if (filtered.isEmpty()) return null
        if (previous == null) return filtered

        val prevMedia = previous.media
        val curMedia = filtered.media
        val deltaMedia =
            when {
                curMedia == null -> null
                prevMedia == null ||
                    prevMedia.persistentId != curMedia.persistentId ||
                    prevMedia.title != curMedia.title -> curMedia
                else ->
                    NowPlayingMediaItem(
                        persistentId = curMedia.persistentId.takeIf { it != null && it != prevMedia.persistentId },
                        title = curMedia.title.takeIf { it != null && it != prevMedia.title },
                        mediaTypes = curMedia.mediaTypes.takeIf { it != null && it != prevMedia.mediaTypes },
                        durationMs = curMedia.durationMs.takeIf { it != null && it != prevMedia.durationMs },
                        album = curMedia.album.takeIf { it != null && it != prevMedia.album },
                        trackNumber = curMedia.trackNumber.takeIf { it != null && it != prevMedia.trackNumber },
                        trackCount = curMedia.trackCount.takeIf { it != null && it != prevMedia.trackCount },
                        artist = curMedia.artist.takeIf { it != null && it != prevMedia.artist },
                        albumArtist = curMedia.albumArtist.takeIf { it != null && it != prevMedia.albumArtist },
                        genre = curMedia.genre.takeIf { it != null && it != prevMedia.genre },
                        likeSupported = curMedia.likeSupported.takeIf { it != null && it != prevMedia.likeSupported },
                        banSupported = curMedia.banSupported.takeIf { it != null && it != prevMedia.banSupported },
                        liked = curMedia.liked.takeIf { it != null && it != prevMedia.liked },
                        banned = curMedia.banned.takeIf { it != null && it != prevMedia.banned },
                        residentOnDevice = curMedia.residentOnDevice.takeIf { it != null && it != prevMedia.residentOnDevice },
                        artworkTransferId = curMedia.artworkTransferId.takeIf { it != null && it != prevMedia.artworkTransferId },
                        chapterCount = curMedia.chapterCount.takeIf { it != null && it != prevMedia.chapterCount },
                    ).takeUnless { it.isEmpty() }
            }

        val prevPb = previous.playback
        val curPb = filtered.playback
        val deltaPlayback =
            when {
                curPb == null -> null
                prevPb == null -> curPb
                else ->
                    NowPlayingPlayback(
                        status = curPb.status.takeIf { it != null && it != prevPb.status },
                        elapsedMs = curPb.elapsedMs.takeIf { it != null && it != prevPb.elapsedMs },
                        queueIndex = curPb.queueIndex.takeIf { it != null && it != prevPb.queueIndex },
                        queueCount = curPb.queueCount.takeIf { it != null && it != prevPb.queueCount },
                        queueChapterIndex = curPb.queueChapterIndex.takeIf { it != null && it != prevPb.queueChapterIndex },
                        shuffleMode = curPb.shuffleMode.takeIf { it != null && it != prevPb.shuffleMode },
                        repeatMode = curPb.repeatMode.takeIf { it != null && it != prevPb.repeatMode },
                        appName = curPb.appName.takeIf { it != null && it != prevPb.appName },
                        libraryUniqueId = curPb.libraryUniqueId.takeIf { it != null && it != prevPb.libraryUniqueId },
                        radioAdvertisement = curPb.radioAdvertisement.takeIf { it != null && it != prevPb.radioAdvertisement },
                        radioStationName = curPb.radioStationName.takeIf { it != null && it != prevPb.radioStationName },
                        playbackSpeedX100 = curPb.playbackSpeedX100.takeIf { it != null && it != prevPb.playbackSpeedX100 },
                        canSetElapsedTime = curPb.canSetElapsedTime.takeIf { it != null && it != prevPb.canSetElapsedTime },
                        queueListAvailable = curPb.queueListAvailable.takeIf { it != null && it != prevPb.queueListAvailable },
                        queueListTransferId = curPb.queueListTransferId.takeIf { it != null && it != prevPb.queueListTransferId },
                        appBundleId = curPb.appBundleId.takeIf { it != null && it != prevPb.appBundleId },
                        queueListContentTransferStartIndex =
                            curPb.queueListContentTransferStartIndex.takeIf {
                                it != null && it != prevPb.queueListContentTransferStartIndex
                            },
                    ).takeUnless { it.isEmpty() }
            }

        return NowPlayingState(media = deltaMedia, playback = deltaPlayback).takeUnless { it.isEmpty() }
    }

    /** Merges a sent delta into the cached last-sent state for subsequent diffing. */
    fun merge(
        base: NowPlayingState?,
        delta: NowPlayingState,
    ): NowPlayingState {
        val mergedMedia =
            when {
                delta.media == null -> base?.media
                base?.media == null -> delta.media
                base.media.persistentId != delta.media.persistentId && delta.media.persistentId != null -> delta.media
                base.media.title != delta.media.title && delta.media.title != null -> delta.media
                else ->
                    NowPlayingMediaItem(
                        persistentId = delta.media.persistentId ?: base.media.persistentId,
                        title = delta.media.title ?: base.media.title,
                        mediaTypes = delta.media.mediaTypes ?: base.media.mediaTypes,
                        durationMs = delta.media.durationMs ?: base.media.durationMs,
                        album = delta.media.album ?: base.media.album,
                        trackNumber = delta.media.trackNumber ?: base.media.trackNumber,
                        trackCount = delta.media.trackCount ?: base.media.trackCount,
                        artist = delta.media.artist ?: base.media.artist,
                        albumArtist = delta.media.albumArtist ?: base.media.albumArtist,
                        genre = delta.media.genre ?: base.media.genre,
                        likeSupported = delta.media.likeSupported ?: base.media.likeSupported,
                        banSupported = delta.media.banSupported ?: base.media.banSupported,
                        liked = delta.media.liked ?: base.media.liked,
                        banned = delta.media.banned ?: base.media.banned,
                        residentOnDevice = delta.media.residentOnDevice ?: base.media.residentOnDevice,
                        artworkTransferId = delta.media.artworkTransferId ?: base.media.artworkTransferId,
                        chapterCount = delta.media.chapterCount ?: base.media.chapterCount,
                    )
            }
        val mergedPlayback =
            when {
                delta.playback == null -> base?.playback
                base?.playback == null -> delta.playback
                else ->
                    NowPlayingPlayback(
                        status = delta.playback.status ?: base.playback.status,
                        elapsedMs = delta.playback.elapsedMs ?: base.playback.elapsedMs,
                        queueIndex = delta.playback.queueIndex ?: base.playback.queueIndex,
                        queueCount = delta.playback.queueCount ?: base.playback.queueCount,
                        queueChapterIndex = delta.playback.queueChapterIndex ?: base.playback.queueChapterIndex,
                        shuffleMode = delta.playback.shuffleMode ?: base.playback.shuffleMode,
                        repeatMode = delta.playback.repeatMode ?: base.playback.repeatMode,
                        appName = delta.playback.appName ?: base.playback.appName,
                        libraryUniqueId = delta.playback.libraryUniqueId ?: base.playback.libraryUniqueId,
                        radioAdvertisement = delta.playback.radioAdvertisement ?: base.playback.radioAdvertisement,
                        radioStationName = delta.playback.radioStationName ?: base.playback.radioStationName,
                        playbackSpeedX100 = delta.playback.playbackSpeedX100 ?: base.playback.playbackSpeedX100,
                        canSetElapsedTime = delta.playback.canSetElapsedTime ?: base.playback.canSetElapsedTime,
                        queueListAvailable = delta.playback.queueListAvailable ?: base.playback.queueListAvailable,
                        queueListTransferId = delta.playback.queueListTransferId ?: base.playback.queueListTransferId,
                        appBundleId = delta.playback.appBundleId ?: base.playback.appBundleId,
                        queueListContentTransferStartIndex =
                            delta.playback.queueListContentTransferStartIndex ?: base.playback.queueListContentTransferStartIndex,
                    )
            }
        return NowPlayingState(media = mergedMedia, playback = mergedPlayback)
    }

    fun encodeNowPlayingUpdateBody(
        state: NowPlayingState,
        subscription: NowPlayingSubscription? = null,
    ): ByteArray {
        val filtered = filter(state, subscription)
        val mediaGroup = filtered.media?.let(::encodeMediaGroup)
        val playbackGroup = filtered.playback?.let(::encodePlaybackGroup)
        val parts = listOfNotNull(mediaGroup, playbackGroup)
        return if (parts.isEmpty()) ByteArray(0) else parts.reduce(ByteArray::plus)
    }

    fun encodeNowPlayingUpdate(
        state: NowPlayingState,
        subscription: NowPlayingSubscription? = null,
    ): ByteArray = Iap2Csm.encode(Iap2MessageIds.NOW_PLAYING_UPDATE, encodeNowPlayingUpdateBody(state, subscription))

    private fun encodeMediaGroup(item: NowPlayingMediaItem): ByteArray? {
        val children = ArrayList<ByteArray>(16)
        item.persistentId?.let { children += Iap2Csm.u64(MEDIA_PERSISTENT_ID, it) }
        item.title?.let { children += Iap2Csm.safeString(MEDIA_TITLE, it) }
        item.mediaTypes?.let { children += Iap2Csm.u32(MEDIA_TYPES, it.toLong()) }
        item.durationMs?.let { children += Iap2Csm.u32(MEDIA_DURATION_MS, it.toLong()) }
        item.album?.let { children += Iap2Csm.safeString(MEDIA_ALBUM, it) }
        item.trackNumber?.let { children += Iap2Csm.u16(MEDIA_TRACK_NUMBER, it.toInt()) }
        item.trackCount?.let { children += Iap2Csm.u16(MEDIA_TRACK_COUNT, it.toInt()) }
        item.artist?.let { children += Iap2Csm.safeString(MEDIA_ARTIST, it) }
        item.albumArtist?.let { children += Iap2Csm.safeString(MEDIA_ALBUM_ARTIST, it) }
        item.genre?.let { children += Iap2Csm.safeString(MEDIA_GENRE, it) }
        item.likeSupported?.let { children += Iap2Csm.bool(MEDIA_LIKE_SUPPORTED, it) }
        item.banSupported?.let { children += Iap2Csm.bool(MEDIA_BAN_SUPPORTED, it) }
        item.liked?.let { children += Iap2Csm.bool(MEDIA_LIKED, it) }
        item.banned?.let { children += Iap2Csm.bool(MEDIA_BANNED, it) }
        item.residentOnDevice?.let { children += Iap2Csm.bool(MEDIA_RESIDENT_ON_DEVICE, it) }
        item.artworkTransferId?.let { children += Iap2Csm.u8(MEDIA_ARTWORK_TRANSFER_ID, it.toInt()) }
        item.chapterCount?.let { children += Iap2Csm.u16(MEDIA_CHAPTER_COUNT, it.toInt()) }
        return if (children.isEmpty()) null else Iap2Csm.group(GROUP_MEDIA_ITEM, children)
    }

    private fun encodePlaybackGroup(pb: NowPlayingPlayback): ByteArray? {
        val children = ArrayList<ByteArray>(17)
        pb.status?.let { children += Iap2Csm.u8(PLAYBACK_STATUS, it.wireValue.toInt()) }
        pb.elapsedMs?.let { children += Iap2Csm.u32(PLAYBACK_ELAPSED_MS, it.toLong()) }
        pb.queueIndex?.let { children += Iap2Csm.u32(PLAYBACK_QUEUE_INDEX, it.toLong()) }
        pb.queueCount?.let { children += Iap2Csm.u32(PLAYBACK_QUEUE_COUNT, it.toLong()) }
        pb.queueChapterIndex?.let { children += Iap2Csm.u32(PLAYBACK_QUEUE_CHAPTER_INDEX, it.toLong()) }
        pb.shuffleMode?.let { children += Iap2Csm.u8(PLAYBACK_SHUFFLE_MODE, it.toInt()) }
        pb.repeatMode?.let { children += Iap2Csm.u8(PLAYBACK_REPEAT_MODE, it.toInt()) }
        pb.appName?.let { children += Iap2Csm.safeString(PLAYBACK_APP_NAME, it) }
        pb.libraryUniqueId?.let { children += Iap2Csm.u64(PLAYBACK_LIBRARY_UNIQUE_ID, it) }
        pb.radioAdvertisement?.let { children += Iap2Csm.bool(PLAYBACK_RADIO_ADVERTISEMENT, it) }
        pb.radioStationName?.let { children += Iap2Csm.safeString(PLAYBACK_RADIO_STATION_NAME, it) }
        pb.playbackSpeedX100?.let { children += Iap2Csm.u16(PLAYBACK_SPEED_X100, it.toInt()) }
        pb.canSetElapsedTime?.let { children += Iap2Csm.bool(PLAYBACK_CAN_SET_ELAPSED_TIME, it) }
        pb.queueListAvailable?.let { children += Iap2Csm.bool(PLAYBACK_QUEUE_LIST_AVAILABLE, it) }
        pb.queueListTransferId?.let { children += Iap2Csm.u8(PLAYBACK_QUEUE_LIST_TRANSFER_ID, it.toInt()) }
        pb.appBundleId?.let { children += Iap2Csm.safeString(PLAYBACK_APP_BUNDLE_ID, it) }
        pb.queueListContentTransferStartIndex?.let { children += Iap2Csm.u32(PLAYBACK_QUEUE_LIST_START_INDEX, it.toLong()) }
        return if (children.isEmpty()) null else Iap2Csm.group(GROUP_PLAYBACK, children)
    }
}
