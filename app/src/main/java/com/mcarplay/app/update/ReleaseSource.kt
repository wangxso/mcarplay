package com.mcarplay.app.update

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class UpdateException(
    val code: String,
    message: String,
) : Exception(message)

enum class ReleaseProvider(
    val releasesUrl: String,
) {
    GITHUB("https://github.com/wangxso/mcarplay/releases"),
    GITEE("https://gitee.com/wangxs12/mcarplay/releases"),
    ;

    fun releasePage(tag: String): String = "$releasesUrl/tag/$tag"
}

data class ReleaseAsset(
    val name: String,
    val url: String,
    val size: Long,
    val sha256: String?,
)

data class UpdateRelease(
    val version: ReleaseVersion,
    val title: String,
    val notes: String,
    val preview: Boolean,
    val apk: ReleaseAsset,
    val checksums: ReleaseAsset?,
    val provider: ReleaseProvider,
) {
    val pageUrl: String get() = provider.releasePage(version.tag)
}

interface ReleaseSource {
    val provider: ReleaseProvider

    fun fetch(
        includePreviews: Boolean,
        job: UpdateJob,
    ): UpdateRelease?

    fun requireDownloadUrl(
        url: String,
        tag: String,
        name: String,
    )

    fun requireTransportUrl(url: String)
}

class GitHubReleaseSource(
    private val transport: UpdateTransport = GitHubHttp,
) : ReleaseSource {
    override val provider: ReleaseProvider = ReleaseProvider.GITHUB

    override fun fetch(
        includePreviews: Boolean,
        job: UpdateJob,
    ): UpdateRelease? {
        val json =
            try {
                transport.text(if (includePreviews) API_URL else STABLE_API_URL, 1_048_576, job)
            } catch (error: UpdateException) {
                if (!includePreviews && error.code == "HTTP_404") return null
                throw error
            }
        val releasesJson = if (includePreviews) json else JSONArray().put(JSONObject(json)).toString()
        return ReleaseJsonParser.latest(releasesJson, includePreviews, provider, ::requireDownloadUrl, requireUploaded = true)
    }

    override fun requireDownloadUrl(
        url: String,
        tag: String,
        name: String,
    ) {
        val uri = runCatching { URI(url) }.getOrNull()
        if (uri == null ||
            uri.scheme != "https" ||
            uri.host != "github.com" ||
            uri.userInfo != null ||
            uri.port != -1 ||
            uri.query != null ||
            uri.fragment != null ||
            uri.path != "/wangxso/mcarplay/releases/download/$tag/$name"
        ) {
            throw UpdateException("UNTRUSTED_URL", "更新下载地址不属于本仓库，已拒绝")
        }
    }

    override fun requireTransportUrl(url: String) {
        val uri = runCatching { URI(url) }.getOrNull()
        val host = uri?.host?.lowercase().orEmpty()
        if (uri?.scheme != "https" ||
            uri.userInfo != null ||
            uri.port !in listOf(-1, 443) ||
            !(host == "github.com" || host == "api.github.com" || host.endsWith(".githubusercontent.com"))
        ) {
            throw UpdateException("UNTRUSTED_REDIRECT", "更新连接跳转到非 GitHub HTTPS 地址，已拒绝")
        }
    }

    companion object {
        const val MAX_APK_BYTES = 100_000_000L
        const val API_URL = "https://api.github.com/repos/wangxso/mcarplay/releases?per_page=20"
        const val STABLE_API_URL = "https://api.github.com/repos/wangxso/mcarplay/releases/latest"
    }
}

class GiteeReleaseSource(
    private val transport: UpdateTransport = GiteeHttp,
) : ReleaseSource {
    override val provider: ReleaseProvider = ReleaseProvider.GITEE

    override fun fetch(
        includePreviews: Boolean,
        job: UpdateJob,
    ): UpdateRelease? {
        val candidates = mutableListOf<Pair<JSONObject, ReleaseVersion>>()
        for (page in 1..MAX_RELEASE_PAGES) {
            job.check()
            val json = transport.text(releasePageUrl(page), 1_048_576, job)
            val releases = ReleaseJsonParser.releaseArray(json, "Gitee 发行列表返回了无法识别的响应")
            for (index in 0 until releases.length()) {
                val release = releases.optJSONObject(index) ?: continue
                val version = ReleaseJsonParser.eligibleVersion(release, includePreviews) ?: continue
                candidates.add(release to version)
            }
            // The API is ordered newest first. Stable-only searches keep paging
            // until a stable release is found or a short page proves the list ended.
            if (candidates.isNotEmpty() || releases.length() < RELEASE_PAGE_SIZE) break
        }
        candidates.sortByDescending { it.second }
        val (release, _) = candidates.firstOrNull() ?: return null
        job.check()
        val releaseId = release.optLong("id", -1).takeIf { it > 0 } ?: return null
        val attachmentUrl = "$ATTACHMENTS_API_URL/$releaseId/attach_files?page=1&per_page=100"
        val attachmentJson = transport.text(attachmentUrl, 1_048_576, job)
        val attachments = ReleaseJsonParser.releaseArray(attachmentJson, "Gitee 附件列表返回了无法识别的响应")
        val hydrated = JSONObject(release.toString()).put("assets", attachments)
        return ReleaseJsonParser.latest(
            JSONArray().put(hydrated).toString(),
            includePreviews,
            provider,
            ::requireDownloadUrl,
            requireUploaded = false,
        )
    }

    override fun requireDownloadUrl(
        url: String,
        tag: String,
        name: String,
    ) {
        val uri = runCatching { URI(url) }.getOrNull()
        val releaseDownloadPath = "/wangxs12/mcarplay/releases/download/$tag/$name"
        val attachmentDownloadPath = Regex("/wangxs12/mcarplay/attach_files/[0-9]+(?:/download)?")
        if (uri == null ||
            uri.scheme != "https" ||
            uri.host != "gitee.com" ||
            uri.userInfo != null ||
            uri.port != -1 ||
            uri.query != null ||
            uri.fragment != null ||
            (uri.path != releaseDownloadPath && !attachmentDownloadPath.matches(uri.path))
        ) {
            throw UpdateException("UNTRUSTED_URL", "Gitee 更新下载地址不属于指定仓库，已拒绝")
        }
    }

    override fun requireTransportUrl(url: String) {
        val uri = runCatching { URI(url) }.getOrNull()
        val host = uri?.host?.lowercase()
        if (uri?.scheme != "https" ||
            host !in TRUSTED_TRANSPORT_HOSTS ||
            uri.userInfo != null ||
            uri.port !in listOf(-1, 443)
        ) {
            throw UpdateException("UNTRUSTED_REDIRECT", "Gitee 更新连接跳转到非 Gitee HTTPS 地址，已拒绝")
        }
    }

    companion object {
        const val API_URL = "https://gitee.com/api/v5/repos/wangxs12/mcarplay/releases?page=1&per_page=50&direction=desc"
        const val ATTACHMENTS_API_URL = "https://gitee.com/api/v5/repos/wangxs12/mcarplay/releases"
        const val RELEASE_PAGE_SIZE = 50
        const val MAX_RELEASE_PAGES = 10
        private val TRUSTED_TRANSPORT_HOSTS = setOf("gitee.com", "foruda.gitee.com")

        private fun releasePageUrl(page: Int): String = API_URL.replace("page=1&", "page=$page&")
    }
}

private object ReleaseJsonParser {
    private const val MAX_APK_BYTES = GitHubReleaseSource.MAX_APK_BYTES

    fun latest(
        json: String,
        includePreviews: Boolean,
        provider: ReleaseProvider,
        requireDownloadUrl: (String, String, String) -> Unit,
        requireUploaded: Boolean,
    ): UpdateRelease? {
        val array = releaseArray(json, "更新服务器返回了无法识别的发行列表")
        val candidates = mutableListOf<UpdateRelease>()
        for (i in 0 until array.length()) {
            val release = array.optJSONObject(i) ?: continue
            val version = eligibleVersion(release, includePreviews) ?: continue
            val tag = version.tag
            val preview = release.optBoolean("prerelease") || version.test != null
            val assets = release.optJSONArray("assets") ?: continue
            val parsed =
                (0 until assets.length()).mapNotNull { index ->
                    assets.optJSONObject(index)?.let { asset(it, version.tag, requireDownloadUrl, requireUploaded) }
                }
            val names = setOf("mcarplay-${version.base}.apk", "mcarplay-${version.tag.removePrefix("v")}.apk")
            val apks = parsed.filter { it.name in names && it.size in 1..MAX_APK_BYTES }
            if (apks.size != 1) continue
            val checksums = parsed.singleOrNull { it.name == "SHA256SUMS.txt" && it.size in 1..65_536 }
            if (apks.single().sha256 == null && checksums == null) continue
            candidates.add(
                UpdateRelease(
                    version,
                    release.optString("name").ifBlank { tag }.take(160),
                    release.optString("body").take(24_000),
                    preview,
                    apks.single(),
                    checksums,
                    provider,
                ),
            )
        }
        return candidates.maxByOrNull { it.version }
    }

    fun releaseArray(
        json: String,
        errorMessage: String,
    ): JSONArray =
        try {
            JSONArray(json)
        } catch (_: JSONException) {
            throw UpdateException("INVALID_RESPONSE", errorMessage)
        }

    fun eligibleVersion(
        release: JSONObject,
        includePreviews: Boolean,
    ): ReleaseVersion? {
        if (release.optBoolean("draft")) return null
        val tag = release.optString("tag_name")
        val version = ReleaseVersion.parse(tag) ?: return null
        if (tag != version.tag) return null
        val preview = release.optBoolean("prerelease") || version.test != null
        if (preview && !includePreviews) return null
        return version
    }

    private fun asset(
        json: JSONObject,
        tag: String,
        requireDownloadUrl: (String, String, String) -> Unit,
        requireUploaded: Boolean,
    ): ReleaseAsset? {
        if (requireUploaded && json.optString("state") != "uploaded") return null
        val name = json.optString("name")
        if (!Regex("[A-Za-z0-9._-]+").matches(name)) return null
        val url = json.optString("browser_download_url")
        if (runCatching { requireDownloadUrl(url, tag, name) }.isFailure) return null
        val digest =
            json
                .optString("digest")
                .takeIf { Regex("sha256:[a-fA-F0-9]{64}").matches(it) }
                ?.substringAfter(':')
                ?.lowercase()
        return ReleaseAsset(name, url, json.optLong("size", -1), digest)
    }
}

object ReleaseChecksum {
    fun checksumFor(
        text: String,
        fileName: String,
    ): String {
        val matches =
            text
                .lineSequence()
                .mapNotNull { line ->
                    val match = Regex("([a-fA-F0-9]{64})\\s+\\*?(?:\\./)?([^/\\s]+)\\s*").matchEntire(line) ?: return@mapNotNull null
                    if (match.groupValues[2] == fileName) match.groupValues[1].lowercase() else null
                }.toList()
        if (matches.size != 1) throw UpdateException("MISSING_CHECKSUM", "发行包缺少唯一有效的 SHA-256 校验值")
        return matches.single()
    }
}

/** The configured update lookup used by the foreground checker and any update-prompt worker. */
class ReleaseSourceSelector(
    private val github: ReleaseSource = GitHubReleaseSource(),
    private val gitee: ReleaseSource = GiteeReleaseSource(),
    private val giteeTimeoutMs: Long = DEFAULT_GITEE_TIMEOUT_MS,
    private val githubCompareTimeoutMs: Long = GITHUB_COMPARE_TIMEOUT_MS,
    private val githubFallbackTimeoutMs: Long = GITHUB_FALLBACK_TIMEOUT_MS,
    private val executor: java.util.concurrent.ExecutorService = DEFAULT_EXECUTOR,
) : AutoCloseable {
    fun fetch(
        channel: UpdateChannel,
        includePreviews: Boolean,
        job: UpdateJob,
    ): UpdateRelease? =
        when (channel) {
            UpdateChannel.GITHUB -> github.fetch(includePreviews, job)
            UpdateChannel.GITEE -> gitee.fetch(includePreviews, job)
            UpdateChannel.AUTOMATIC -> fetchAutomatically(includePreviews, job)
        }

    private fun fetchAutomatically(
        includePreviews: Boolean,
        job: UpdateJob,
    ): UpdateRelease? {
        // Start both lookups together so a blocked GitHub does not serialize behind Gitee.
        job.check()
        val giteeJob = UpdateJob()
        val githubJob = UpdateJob()
        val giteeFuture: Future<UpdateRelease?> = executor.submit<UpdateRelease?> { gitee.fetch(includePreviews, giteeJob) }
        val githubFuture: Future<UpdateRelease?> = executor.submit<UpdateRelease?> { github.fetch(includePreviews, githubJob) }
        try {
            val giteeRelease = awaitOptional(giteeFuture, giteeTimeoutMs, giteeJob, job)
            val githubRelease =
                if (giteeRelease == null) {
                    awaitRequired(githubFuture, githubFallbackTimeoutMs, githubJob, job)
                } else {
                    awaitOptional(githubFuture, githubCompareTimeoutMs, githubJob, job)
                }
            return when {
                giteeRelease == null -> githubRelease
                githubRelease == null -> giteeRelease
                githubRelease.version > giteeRelease.version -> githubRelease
                else -> giteeRelease
            }
        } finally {
            cancelIfRunning(giteeFuture, giteeJob)
            cancelIfRunning(githubFuture, githubJob)
        }
    }

    private fun awaitOptional(
        future: Future<UpdateRelease?>,
        timeoutMs: Long,
        childJob: UpdateJob,
        parentJob: UpdateJob,
    ): UpdateRelease? =
        try {
            await(future, timeoutMs, parentJob)
        } catch (error: ExecutionException) {
            parentJob.check()
            if (error.cause is Error) throw error.cause as Error
            null
        } catch (_: TimeoutException) {
            cancelIfRunning(future, childJob)
            null
        }

    private fun awaitRequired(
        future: Future<UpdateRelease?>,
        timeoutMs: Long,
        childJob: UpdateJob,
        parentJob: UpdateJob,
    ): UpdateRelease? =
        try {
            await(future, timeoutMs, parentJob)
        } catch (error: ExecutionException) {
            parentJob.check()
            val cause = error.cause
            if (cause is Error) throw cause
            if (cause is Exception) throw cause
            throw UpdateException("UPDATE_FAILED", "更新检查失败")
        } catch (_: TimeoutException) {
            cancelIfRunning(future, childJob)
            throw UpdateException("UPDATE_TIMEOUT", "更新检查超时")
        }

    private fun await(
        future: Future<UpdateRelease?>,
        timeoutMs: Long,
        parentJob: UpdateJob,
    ): UpdateRelease? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1))
        while (true) {
            parentJob.check()
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) throw TimeoutException()
            try {
                return future.get(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS)
            } catch (_: TimeoutException) {
                if (System.nanoTime() >= deadline) throw TimeoutException()
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw UpdateException("CANCELLED", "更新操作已取消")
            }
        }
    }

    private fun cancelIfRunning(
        future: Future<*>,
        childJob: UpdateJob,
    ) {
        if (!future.isDone) {
            childJob.cancel()
            future.cancel(true)
        }
    }

    override fun close() {
        if (executor !== DEFAULT_EXECUTOR) executor.shutdownNow()
    }

    companion object {
        const val DEFAULT_GITEE_TIMEOUT_MS = 6_000L
        const val GITHUB_FALLBACK_TIMEOUT_MS = 45_000L
        const val GITHUB_COMPARE_TIMEOUT_MS = 6_000L
        private val DEFAULT_EXECUTOR =
            Executors.newCachedThreadPool { runnable ->
                Thread(runnable, "gitee-update-source").apply { isDaemon = true }
            }
    }
}
