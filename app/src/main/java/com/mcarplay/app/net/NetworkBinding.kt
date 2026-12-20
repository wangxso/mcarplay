package com.mcarplay.app.net

/** Owns one request and its process binding; network values may be recreated by callbacks. */
internal class NetworkBinding<N : Any, R : Any>(
    private val bindProcess: (N?) -> Boolean,
    private val isUsable: (N) -> Boolean,
) {
    private var request: R? = null
    private var network: N? = null
    private var consumer: String? = null

    /** current() 主动清掉、但同一请求的 onLost 尚未到达的网络；onLost 到达时仍需通知一次。 */
    private var invalidated: N? = null

    @Synchronized
    fun replaceRequest(
        next: R?,
        verifiedNetwork: N? = null,
    ): R? {
        val previous = request
        request = next
        if (next == null || verifiedNetwork == null || network != verifiedNetwork) {
            clearNetwork()
            consumer = null
        }
        invalidated = null
        return previous
    }

    @Synchronized
    fun isCurrent(owner: R): Boolean = request === owner

    @Synchronized
    fun claim(id: String): N? = current()?.also { consumer = id }

    @Synchronized
    fun currentFor(id: String): N? = if (consumer == id) current() else null

    @Synchronized
    fun bind(
        owner: R,
        candidate: N,
    ): Boolean {
        if (request !== owner) return false
        if (network == candidate) return true
        if (!bindProcess(candidate)) return false
        network = candidate
        invalidated = null
        return true
    }

    fun lost(
        owner: R,
        lost: N,
        notify: (String?) -> Unit = {},
    ): Boolean {
        val affected =
            synchronized(this) {
                if (request !== owner) return false
                when (lost) {
                    network -> clearNetwork()
                    invalidated -> invalidated = null
                    else -> return false
                }
                consumer.also { consumer = null }
            }
        notify(affected)
        return true
    }

    @Synchronized
    fun current(): N? {
        val current = network ?: return null
        if (!isUsable(current)) {
            clearNetwork()
            invalidated = current
            return null
        }
        return current
    }

    private fun clearNetwork() {
        if (network == null) return
        network = null
        bindProcess(null)
    }
}
