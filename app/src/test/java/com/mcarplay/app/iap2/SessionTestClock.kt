package com.mcarplay.app.iap2

import com.mcarplay.app.transport.Iap2LinkChannel

/** Give the peer time to deliver its replies, then advance the session deadline on a silent read. */
internal class SessionTestClock {
    private var nanos = 0L

    fun nowNanos(): Long = nanos

    fun receive(
        channel: Iap2LinkChannel,
        timeoutMillis: Long,
    ): Iap2LinkEngine.Event.Control? =
        channel.recvControlPacket(minOf(timeoutMillis, 100L)) ?: run {
            nanos += timeoutMillis * 1_000_000L
            null
        }
}
