package com.mcarplay.app.net

/** Owns one request and its process binding; network values may be recreated by callbacks. */
internal class NetworkBinding<N : Any, R : Any>(
    private val bindProcess: (N?) -> Boolean,
    private val isUsable: (N) -> Boolean,
    private val isProcessBound: ((N) -> Boolean)? = null,
) {
    enum class Failure {
        REQUEST_RELEASED,
        REQUEST_REPLACED,
        CANDIDATE_UNAVAILABLE,
        PROCESS_FALSE,
        PROCESS_EXCEPTION,
        PROCESS_MISMATCH,
        BIND_INVALIDATED,
    }

    private enum class Cleanup { RELEASED, DIFFERENT, UNCONFIRMED }

    private var request: R? = null
    private var generation = 0L
    private var network: N? = null
    private var ownedRoute: N? = null
    private var borrowedRoute: N? = null
    private var pendingCleanup: N? = null
    private var consumer: String? = null
    private var pending: N? = null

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
        deferPublication: Boolean = false,
    ): R? {
        val previous = request
        request = next
        val installed = ++generation
        val cleanup = pendingCleanup
        pendingCleanup = null
        val keepBinding =
            (preserveClaim && consumer != null && network != null) ||
                (next != null && verifiedNetwork != null && network == verifiedNetwork)
        if (!keepBinding) {
            consumer = null
            clearNetwork()
        }
        if (generation != installed) return previous
        pending = verifiedNetwork.takeIf { deferPublication }
        invalidated = null
        if (cleanup != null && cleanup != network) {
            unbindIfConfirmed(cleanup)
            if (generation == installed && ownedRoute == cleanup) ownedRoute = null
        }
        return previous
    }

    @Synchronized
    fun isCurrent(owner: R): Boolean = request === owner

    @Synchronized
    fun requestGeneration(): Long = generation

    @Synchronized
    fun isReplaced(owner: R): Boolean = request != null && request !== owner

    @Synchronized
    fun installIfVacant(next: R): Boolean {
        if (request != null) return false
        replaceRequest(next, preserveClaim = true)
        return true
    }

    @Synchronized
    fun requestFor(candidate: N): R? = request?.takeIf { network == candidate }

    @Synchronized
    fun pendingNetwork(): N? {
        if (pending != null && consumer != null) current()
        return pending
    }

    @Synchronized
    fun publish(
        owner: R,
        candidate: N,
        confirm: () -> Boolean,
    ): Boolean {
        val started = generation
        if (request !== owner || pending != candidate || current() != candidate || generation != started) return false
        if (!confirm() || generation != started || network != candidate || pending != candidate) return false
        pending = null
        return true
    }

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
    fun claim(
        id: String,
        canClaimPending: (R) -> Boolean = { false },
    ): N? {
        val started = generation
        val active = current() ?: return null
        if (pending != null && request?.let(canClaimPending) != true) return null
        if (generation != started || network != active) return null
        consumer = id
        return active
    }

    @Synchronized
    fun currentFor(id: String): N? = if (consumer == id) current() else null

    fun bind(
        owner: R,
        candidate: N,
        validateForPublication: (() -> Boolean)? = null,
        onFailure: (Failure) -> Unit = {},
    ): Boolean {
        val failure = tryBind(owner, candidate, validateForPublication) ?: return true
        onFailure(failure)
        return false
    }

    @Synchronized
    private fun tryBind(
        owner: R,
        candidate: N,
        validateForPublication: (() -> Boolean)?,
    ): Failure? {
        val started = generation
        if (request == null) return Failure.REQUEST_RELEASED
        if (request !== owner) return Failure.REQUEST_REPLACED
        if (!isUsable(candidate)) return Failure.CANDIDATE_UNAVAILABLE
        val alreadyBound = if (isProcessBound == null) network == candidate else processMatches(candidate)
        if (validateForPublication?.invoke() == false) return Failure.BIND_INVALIDATED
        if (generation != started) return Failure.REQUEST_REPLACED
        if (network == candidate && alreadyBound == true) {
            if (validateForPublication != null) pending = candidate
            return null
        }
        if (alreadyBound == false && borrowedRoute == candidate) borrowedRoute = null
        if (alreadyBound == false && pendingCleanup == candidate) {
            pendingCleanup = null
            if (ownedRoute == candidate) ownedRoute = null
        }
        if (network == candidate) {
            network = null
            invalidated = candidate
            if (ownedRoute == candidate) {
                if (alreadyBound == null) pendingCleanup = candidate else ownedRoute = null
            }
        }
        val previousOwned = ownedRoute
        val ownsCandidate =
            when (alreadyBound) {
                true -> previousOwned == candidate || pendingCleanup == candidate
                false -> true
                null -> borrowedRoute != candidate
            }
        if (!ownsCandidate) borrowedRoute = candidate
        val applied =
            try {
                bindProcess(candidate)
            } catch (_: Exception) {
                null
            }
        if (applied == false) return Failure.PROCESS_FALSE
        if (applied == null && alreadyBound != false) return Failure.PROCESS_EXCEPTION
        if (generation == started && ownsCandidate) ownedRoute = candidate
        val failure =
            when {
                applied == null -> Failure.PROCESS_EXCEPTION
                processMatches(candidate) != true -> Failure.PROCESS_MISMATCH
                validateForPublication?.invoke() == false -> Failure.BIND_INVALIDATED
                else -> null
            }
        if (generation != started) {
            if (request == null && generation == started + 1 && network == null && ownsCandidate && alreadyBound != true) {
                ownedRoute = candidate
                releaseOwned(candidate)
            }
            return if (request == null) Failure.REQUEST_RELEASED else Failure.REQUEST_REPLACED
        }
        if (failure != null) {
            releaseOwned(candidate, awaitingReadback = failure == Failure.PROCESS_MISMATCH || failure == Failure.PROCESS_EXCEPTION)
            if (generation == started && previousOwned != null && network == previousOwned) ownedRoute = previousOwned
            return failure
        }
        ownedRoute = candidate.takeIf { ownsCandidate }
        borrowedRoute = candidate.takeUnless { ownsCandidate }
        pendingCleanup = null
        network = candidate
        if (validateForPublication != null) pending = candidate
        invalidated = null
        return null
    }

    fun lost(
        owner: R,
        lost: N,
        notify: (String?) -> Unit = {},
    ): Boolean {
        val affected =
            synchronized(this) {
                if (request !== owner) return false
                val started = generation
                val affected = consumer
                when (lost) {
                    network -> clearNetwork()
                    invalidated -> invalidated = null
                    else -> return false
                }
                if (generation == started) consumer = null
                affected
            }
        notify(affected)
        return true
    }

    @Synchronized
    fun current(includePending: Boolean = true): N? {
        if (!includePending && pending != null) return null
        val current = network ?: return null
        val started = generation
        val usable = isUsable(current)
        val matches = if (usable) processMatches(current) else null
        if (generation != started || network != current) return null
        if (matches != true) {
            if (matches == false && ownedRoute == current) ownedRoute = null
            if (matches == false && borrowedRoute == current) borrowedRoute = null
            clearNetwork()
            if (generation == started) invalidated = current
            return null
        }
        return current
    }

    private fun processMatches(candidate: N): Boolean? =
        try {
            isProcessBound?.invoke(candidate) ?: true
        } catch (_: Exception) {
            null
        }

    private fun unbindIfConfirmed(candidate: N): Cleanup {
        val started = generation
        val matches = processMatches(candidate) ?: return Cleanup.UNCONFIRMED
        if (!matches || generation != started) return Cleanup.DIFFERENT
        val released =
            try {
                bindProcess(null)
            } catch (_: Exception) {
                false
            }
        return if (released) Cleanup.RELEASED else Cleanup.UNCONFIRMED
    }

    private fun releaseOwned(
        candidate: N,
        awaitingReadback: Boolean = false,
    ) {
        if (ownedRoute != candidate) return
        val started = generation
        val outcome = unbindIfConfirmed(candidate)
        if (generation != started) return
        if (outcome == Cleanup.UNCONFIRMED || awaitingReadback && outcome == Cleanup.DIFFERENT) {
            pendingCleanup = candidate
        } else {
            ownedRoute = null
            if (pendingCleanup == candidate) pendingCleanup = null
        }
    }

    private fun clearNetwork() {
        val previous = network ?: return
        if (consumer != null) pending = null
        network = null
        releaseOwned(previous)
    }
}
