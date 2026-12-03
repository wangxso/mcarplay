package com.mcarplay.app.iap2

/** One instance per control link. An accepted enqueue says nothing about delivery to the accessory. */
internal class Iap2Notifications(
    private val idempotent: Boolean,
) {
    private var lastWirelessAvailable: Boolean? = null
    private var identifierQueued = false
    private var identifierRetryUsed = false

    fun sendWirelessAvailability(
        available: Boolean,
        enqueue: (ByteArray) -> Boolean,
    ): Boolean {
        if (idempotent && lastWirelessAvailable == available) return false
        if (!enqueue(Iap2Csm.u8(0, if (available) 1 else 0))) return false
        lastWirelessAvailable = available
        return true
    }

    /** Both missing credentials and repeated StartSession draw on the same single retry. */
    fun sendTransportIdentifier(
        declared: Boolean?,
        retry: Boolean,
        enqueue: () -> Unit,
    ): Boolean {
        if (idempotent && declared == false) return false
        if (retry) {
            if (!idempotent || !identifierQueued || identifierRetryUsed) return false
            identifierRetryUsed = true
        } else if (idempotent && identifierQueued) {
            return false
        }
        enqueue()
        identifierQueued = true
        return true
    }

    companion object {
        // Protocol-only opt-in for experimental builds. Both transports use this default.
        const val IDEMPOTENCE_ENABLED = false
    }
}
