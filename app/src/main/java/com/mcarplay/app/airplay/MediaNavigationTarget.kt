package com.mcarplay.app.airplay

import com.mcarplay.app.iap2.NowPlayingState
import com.mcarplay.app.iap2.RouteGuidance

/** Receives asynchronous media and navigation snapshots from the session bridge. */
interface MediaNavigationTarget {
    var onNowPlayingSeek: ((Long) -> Unit)?

    fun updateNowPlaying(
        state: NowPlayingState?,
        artworkJpeg: ByteArray? = null,
        artworkKey: String? = null,
    )

    fun updateRouteGuidance(guidance: RouteGuidance?)

    /** Re-emits the active navigation snapshot unchanged so receivers that expire static guidance stay alive. */
    fun refreshRouteGuidance() {}
}
