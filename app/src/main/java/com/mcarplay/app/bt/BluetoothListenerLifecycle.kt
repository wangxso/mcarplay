package com.mcarplay.app.bt

/**
 * Serializes listener startup with normal stop and cross-package preemption.
 *
 * A start request captures the current generation. If stop/preemption reaches the lock first,
 * the stale request is rejected instead of reopening SDP after the listener has already yielded.
 */
internal class BluetoothListenerLifecycle {
    private val lock = Any()

    @Volatile
    private var generation = 0L

    fun currentGeneration(): Long = synchronized(lock) { generation }

    fun <T : Any> start(block: () -> T): T? {
        val requestedGeneration = generation
        return startAfter(requestedGeneration, block)
    }

    fun <T : Any> startAfter(
        requestedGeneration: Long,
        block: () -> T,
    ): T? =
        synchronized(lock) {
            if (requestedGeneration != generation) null else block()
        }

    fun <T : Any> stop(block: () -> T): T =
        synchronized(lock) {
            generation++
            block()
        }

    fun <T : Any> preemptIfCurrent(
        token: Long,
        isCurrent: (Long) -> Boolean,
        block: () -> T,
    ): T? =
        synchronized(lock) {
            if (!isCurrent(token)) return null
            generation++
            block()
        }

    fun <T : Any> withCurrentGeneration(
        expectedGeneration: Long,
        block: () -> T,
    ): T? =
        synchronized(lock) {
            if (generation == expectedGeneration) block() else null
        }

    fun <T : Any> withLock(block: () -> T): T = synchronized(lock) { block() }
}
