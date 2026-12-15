package com.mcarplay.app.transport

import com.mcarplay.app.iap2.Iap2LinkEngine

/** Only the old, already established inbound link may own this window. */
internal class WifiLossProbeWindow(
    private val startedAt: Long,
    private val stillLost: () -> Boolean,
) {
    private var firstProbe: Long? = null
    var finished = false
        private set

    fun shouldRelease(
        bytes: ByteArray,
        now: Long,
    ): Boolean {
        if (finished) return false
        if (now - startedAt !in 0L..30_000L || !stillLost() || !bytes.contentEquals(Iap2LinkEngine.MARKER)) {
            finished = true
            return false
        }
        val previous = firstProbe
        firstProbe = now
        if (previous == null || now - previous !in 250L..3_000L) return false
        finished = true
        return true
    }
}
