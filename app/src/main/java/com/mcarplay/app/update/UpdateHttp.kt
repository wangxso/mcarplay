package com.mcarplay.app.update

import com.mcarplay.app.net.InternetRoute
import java.io.Closeable
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class UpdateJob {
    private val cancelled = AtomicBoolean(false)
    private val cancellationHandlers = ConcurrentHashMap<Int, () -> Unit>()
    private val nextHandlerId = AtomicInteger()
    val isCancelled: Boolean get() = cancelled.get()

    fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        cancellationHandlers.entries.toList().forEach { (id, handler) ->
            if (cancellationHandlers.remove(id, handler)) runCatching(handler)
        }
    }

    fun onCancel(handler: () -> Unit): Closeable {
        if (cancelled.get()) {
            runCatching(handler)
            return Closeable {}
        }
        val id = nextHandlerId.incrementAndGet()
        cancellationHandlers[id] = handler
        if (cancelled.get() && cancellationHandlers.remove(id) != null) runCatching(handler)
        return Closeable { cancellationHandlers.remove(id) }
    }

    fun check() {
        if (cancelled.get()) throw UpdateException("CANCELLED", "更新操作已取消")
    }
}

object UpdateJobs {
    private var active: UpdateJob? = null

    @Synchronized fun acquire(): UpdateJob? = if (active != null) null else UpdateJob().also { active = it }

    @Synchronized fun release(job: UpdateJob) {
        if (active === job) active = null
    }
}

class UpdateResponse(
    val input: InputStream,
    private val cleanup: () -> Unit = {},
) : Closeable {
    override fun close() {
        try {
            input.close()
        } finally {
            cleanup()
        }
    }
}

fun interface UpdateTransport {
    fun open(
        url: String,
        job: UpdateJob,
    ): UpdateResponse
}

object GitHubHttp : UpdateTransport {
    override fun open(
        url: String,
        job: UpdateJob,
    ): UpdateResponse {
        var current = url
        repeat(6) {
            job.check()
            GitHubReleaseSource().requireTransportUrl(current)
            // 投屏/入网路径会把进程默认网络绑到车机热点，热点可能没有外网；
            // 显式选一个可用网络，避免更新请求跟着默认路由撞死。
            val connection = InternetRoute.openConnection(URI(current).toURL()) as HttpURLConnection
            val cancellation = job.onCancel { connection.disconnect() }
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 15_000
                connection.readTimeout = 20_000
                connection.setRequestProperty("User-Agent", "mcarplay-updater")
                connection.setRequestProperty("Accept", "application/vnd.github+json, application/octet-stream")
                connection.setRequestProperty("Accept-Encoding", "identity")
                val status = connection.responseCode
                job.check()
                if (status in listOf(301, 302, 303, 307, 308)) {
                    val location =
                        connection.getHeaderField("Location")
                            ?: throw UpdateException("BAD_REDIRECT", "GitHub 返回了无效的下载跳转")
                    current = URI(current).resolve(location).toString()
                    cancellation.close()
                    connection.disconnect()
                } else {
                    if (status == 403 || status == 429) throw UpdateException("RATE_LIMIT", "GitHub 请求受限，请稍后重试或打开发行页")
                    if (status != 200) throw UpdateException("HTTP_$status", "GitHub 请求失败（HTTP $status），请稍后重试")
                    return UpdateResponse(connection.inputStream) {
                        cancellation.close()
                        connection.disconnect()
                    }
                }
            } catch (error: Exception) {
                cancellation.close()
                connection.disconnect()
                throw error
            }
        }
        throw UpdateException("REDIRECT_LIMIT", "GitHub 下载跳转次数过多，已停止")
    }
}

private class GiteeHttpTransport(
    private val connectTimeoutMs: Int,
    private val readTimeoutMs: Int,
) : UpdateTransport {
    override fun open(
        url: String,
        job: UpdateJob,
    ): UpdateResponse {
        var current = url
        repeat(6) {
            job.check()
            GiteeReleaseSource().requireTransportUrl(current)
            // 投屏/入网路径会把进程默认网络绑到车机热点，热点可能没有外网；
            // 显式选一个可用网络，避免更新请求跟着默认路由撞死。
            val connection = InternetRoute.openConnection(URI(current).toURL()) as HttpURLConnection
            val cancellation = job.onCancel { connection.disconnect() }
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = connectTimeoutMs
                connection.readTimeout = readTimeoutMs
                connection.setRequestProperty("User-Agent", "mcarplay-updater")
                connection.setRequestProperty("Accept", "application/json, application/octet-stream")
                connection.setRequestProperty("Accept-Encoding", "identity")
                val status = connection.responseCode
                job.check()
                if (status in listOf(301, 302, 303, 307, 308)) {
                    val location =
                        connection.getHeaderField("Location")
                            ?: throw UpdateException("BAD_REDIRECT", "Gitee 返回了无效的下载跳转")
                    current = URI(current).resolve(location).toString()
                    cancellation.close()
                    connection.disconnect()
                } else {
                    if (status == 401 || status == 403 || status == 429) {
                        throw UpdateException("GITEE_API_UNAVAILABLE", "Gitee 匿名请求暂不可用，请切换自动频道或稍后重试")
                    }
                    if (status != 200) throw UpdateException("GITEE_HTTP_$status", "Gitee 请求失败（HTTP $status），请稍后重试")
                    return UpdateResponse(connection.inputStream) {
                        cancellation.close()
                        connection.disconnect()
                    }
                }
            } catch (error: Exception) {
                cancellation.close()
                connection.disconnect()
                throw error
            }
        }
        throw UpdateException("REDIRECT_LIMIT", "Gitee 下载跳转次数过多，已停止")
    }
}

object GiteeHttp : UpdateTransport {
    const val CONNECT_TIMEOUT_MS = 5_000
    const val READ_TIMEOUT_MS = 5_000
    private val transport = GiteeHttpTransport(CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)

    override fun open(
        url: String,
        job: UpdateJob,
    ): UpdateResponse = transport.open(url, job)
}

object GiteeDownloadHttp : UpdateTransport {
    const val CONNECT_TIMEOUT_MS = 10_000
    const val READ_TIMEOUT_MS = 30_000
    private val transport = GiteeHttpTransport(CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)

    override fun open(
        url: String,
        job: UpdateJob,
    ): UpdateResponse = transport.open(url, job)
}

fun UpdateTransport.text(
    url: String,
    limit: Int,
    job: UpdateJob,
): String =
    open(url, job).use { response ->
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            job.check()
            val count = response.input.read(buffer)
            if (count < 0) break
            if (output.size() + count > limit) throw UpdateException("RESPONSE_TOO_LARGE", "更新服务器返回内容过大，已停止")
            output.write(buffer, 0, count)
        }
        job.check()
        output.toString(Charsets.UTF_8.name())
    }
