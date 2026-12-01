package com.mcarplay.app.bt

import java.util.Locale

/**
 * 一次「车机蓝牙 ACL 连上」触发的自动启动请求。
 *
 * [id] 只在当前进程内有效；服务、控制器和诊断记录用它判断自己是否仍代表最新请求。
 */
internal data class AutoConnectRequest(
    val id: Long,
    val peerAddress: String,
    val acceptedAtMs: Long,
)

/**
 * 自动启动请求的去重与取消状态。
 *
 * 车机可能在一次连接中重复发送 `ACTION_ACL_CONNECTED`。每个请求都会排队一条前台服务
 * intent；不去重会在冷启动时重复执行投屏令牌申请和会话初始化。同一地址在
 * [duplicateWindowMs] 内、且中间没有 ACL 断开时只接受第一次。
 *
 * [cancelAll] 用于用户关闭自动连接或手动操作。它作废尚未通过最后一次检查的排队启动；
 * 已经建立的连接仍由控制器管理，不会被这里直接拆除。所有方法线程安全，因为广播接收器、
 * 前台服务和重试线程都会访问它。
 */
internal class AutoConnectRequestTracker(
    private val duplicateWindowMs: Long = DEFAULT_DUPLICATE_WINDOW_MS,
) {
    private val lock = Any()
    private val lastAcceptedAt = LinkedHashMap<String, Long>()
    private var nextId = 0L
    private var active: AutoConnectRequest? = null

    fun onAclConnected(
        peerAddress: String,
        nowMs: Long,
    ): AutoConnectRequest? =
        synchronized(lock) {
            val key = normalize(peerAddress)
            prune(nowMs)
            val previous = lastAcceptedAt[key]
            if (previous != null && nowMs - previous in 0 until duplicateWindowMs) {
                return@synchronized null
            }
            val request =
                AutoConnectRequest(
                    id = ++nextId,
                    peerAddress = peerAddress,
                    acceptedAtMs = nowMs,
                )
            lastAcceptedAt[key] = nowMs
            active = request
            request
        }

    /**
     * ACL 断开后允许同一地址的下一次连接立即重新触发。
     * 不取消 [active]：已交付热点凭据的 Wi-Fi 交接仍可能依赖当前启动。
     */
    fun onAclDisconnected(peerAddress: String) {
        synchronized(lock) {
            lastAcceptedAt.remove(normalize(peerAddress))
        }
    }

    /** 取消当前及所有去重记录，返回被取消的请求（如果有）。 */
    fun cancelAll(): AutoConnectRequest? =
        synchronized(lock) {
            val cancelled = active
            active = null
            lastAcceptedAt.clear()
            cancelled
        }

    /** 只取消属于指定车机的当前请求；用于 ACL 断开的普通收尾，不能误伤其它车机。 */
    fun cancelIfCurrent(peerAddress: String?): AutoConnectRequest? =
        synchronized(lock) {
            val cancelled = active ?: return@synchronized null
            if (!peerAddress.isNullOrBlank() && !sameKnownPeer(cancelled.peerAddress, peerAddress)) {
                return@synchronized null
            }
            active = null
            lastAcceptedAt.remove(normalize(cancelled.peerAddress))
            cancelled
        }

    fun active(): AutoConnectRequest? = synchronized(lock) { active }

    /** [requestId] 是否仍是当前请求；[peerAddress] 非空时还必须指向同一台车机。 */
    fun isCurrent(
        requestId: Long,
        peerAddress: String? = null,
    ): Boolean =
        synchronized(lock) {
            val request = active ?: return@synchronized false
            request.id == requestId && peerMatches(request.peerAddress, peerAddress)
        }

    /**
     * 控制器在重试入口使用：重试不携带请求号，只确认当前仍允许该车机的自动启动。
     * 空地址表示自动模式尚未选定目标，接受任何仍有效的请求。
     */
    fun isActiveForPeer(peerAddress: String?): Boolean =
        synchronized(lock) {
            val request = active ?: return@synchronized false
            peerMatches(request.peerAddress, peerAddress)
        }

    private fun prune(nowMs: Long) {
        lastAcceptedAt.entries.removeIf { (_, acceptedAt) -> nowMs - acceptedAt >= duplicateWindowMs }
    }

    private fun normalize(address: String): String = address.trim().uppercase(Locale.ROOT)

    private fun peerMatches(
        acceptedPeer: String,
        requestedPeer: String?,
    ): Boolean = requestedPeer.isNullOrBlank() || sameKnownPeer(acceptedPeer, requestedPeer)

    companion object {
        /** 足够覆盖系统重复投递，又不会吞掉一次真实的断开后再连接。 */
        internal const val DEFAULT_DUPLICATE_WINDOW_MS = 2_000L
    }
}

/** 生产进程内唯一的自动启动请求门。 */
internal object AutoConnectRequests {
    private val tracker = AutoConnectRequestTracker()

    fun onAclConnected(
        peerAddress: String,
        nowMs: Long,
    ): AutoConnectRequest? = tracker.onAclConnected(peerAddress, nowMs)

    fun onAclDisconnected(peerAddress: String) = tracker.onAclDisconnected(peerAddress)

    fun cancelAll(): AutoConnectRequest? = tracker.cancelAll()

    fun cancelIfCurrent(peerAddress: String?): AutoConnectRequest? = tracker.cancelIfCurrent(peerAddress)

    fun active(): AutoConnectRequest? = tracker.active()

    fun isCurrent(
        requestId: Long,
        peerAddress: String? = null,
    ): Boolean = tracker.isCurrent(requestId, peerAddress)

    fun isActiveForPeer(peerAddress: String?): Boolean = tracker.isActiveForPeer(peerAddress)
}
