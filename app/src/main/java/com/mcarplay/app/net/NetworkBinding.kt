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

    /**
     * 替换回调请求。默认清空网络和 consumer；[preserveClaim] 为 true 且已有 attempt 占用时，
     * 保留已绑定网络与 claim，直到新请求回调成功绑定，避免同轮重绑被误判为 Wi-Fi 丢失。
     */
    @Synchronized
    fun replaceRequest(
        next: R?,
        verifiedNetwork: N? = null,
        preserveClaim: Boolean = false,
    ): R? {
        val previous = request
        request = next
        val keepBinding =
            (preserveClaim && consumer != null && network != null) ||
                (next != null && verifiedNetwork != null && network == verifiedNetwork)
        if (!keepBinding) {
            clearNetwork()
            consumer = null
        }
        invalidated = null
        return previous
    }

    @Synchronized
    fun isCurrent(owner: R): Boolean = request === owner

    @Synchronized
    fun isReplaced(owner: R): Boolean = request != null && request !== owner

    @Synchronized
    fun requestFor(candidate: N): R? = request?.takeIf { network == candidate }

    @Synchronized
    fun retireForRebind(owner: R): Boolean {
        if (request !== owner) return false
        replaceRequest(null, preserveClaim = true)
        return true
    }

    @Synchronized
    fun retireIfUnclaimed(owner: R): Boolean {
        if (request !== owner || consumer != null) return false
        replaceRequest(null)
        return true
    }

    @Synchronized
    fun whenUnbound(action: () -> Unit) {
        if (request == null && network == null) action()
    }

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
