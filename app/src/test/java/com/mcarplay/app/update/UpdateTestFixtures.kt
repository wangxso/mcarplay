package com.mcarplay.app.update

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import java.io.ByteArrayInputStream
import java.security.MessageDigest

internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal fun assetJson(
    tag: String,
    name: String = "mcarplay-${requireNotNull(ReleaseVersion.parse(tag)).base}.apk",
    bytes: ByteArray = "test apk".toByteArray(),
    provider: ReleaseProvider = ReleaseProvider.GITHUB,
): JSONObject =
    JSONObject()
        .put("name", name)
        .put("state", "uploaded")
        .put("browser_download_url", "${provider.releasesUrl}/download/$tag/$name")
        .put("size", bytes.size)
        .put("digest", if (provider == ReleaseProvider.GITHUB) "sha256:${sha256(bytes)}" else JSONObject.NULL)

internal fun releaseJson(tag: String = "v0.1.2-test.1"): JSONObject =
    JSONObject()
        .put("tag_name", tag)
        .put("name", "Release $tag")
        .put("body", "Release notes")
        .put("draft", false)
        .put("prerelease", tag.contains("-test."))
        .put("assets", JSONArray().put(assetJson(tag)))

internal fun testRelease(bytes: ByteArray = "test apk".toByteArray()): UpdateRelease {
    val tag = "v0.1.2-test.1"
    val json = releaseJson(tag).put("assets", JSONArray().put(assetJson(tag, bytes = bytes)))
    val transport = MemoryTransport(mapOf(GitHubReleaseSource.API_URL to JSONArray().put(json).toString().toByteArray()))
    return requireNotNull(GitHubReleaseSource(transport).fetch(true, UpdateJob()))
}

internal fun giteeAssetJson(
    tag: String,
    name: String = "mcarplay-${requireNotNull(ReleaseVersion.parse(tag)).base}.apk",
    bytes: ByteArray = "test apk".toByteArray(),
): JSONObject =
    JSONObject()
        .put("name", name)
        .put("browser_download_url", "${ReleaseProvider.GITEE.releasesUrl}/download/$tag/$name")
        .put("size", bytes.size)

internal fun giteeReleaseJson(tag: String = "v0.1.2-test.1"): JSONObject =
    JSONObject()
        .put("id", giteeReleaseId(tag))
        .put("tag_name", tag)
        .put("name", "Release $tag")
        .put("body", "Release notes")
        .put("draft", false)
        .put("prerelease", tag.contains("-test."))
        .put(
            "assets",
            JSONArray().put(giteeAssetJson(tag)).put(giteeAssetJson(tag, "SHA256SUMS.txt", sha256("test apk".toByteArray()).toByteArray())),
        )

internal fun giteeReleaseId(tag: String): Long {
    val version = requireNotNull(ReleaseVersion.parse(tag))
    return 1_000_000_000L + version.versionCode + (version.test ?: 0)
}

internal fun giteeDiscoveryTransport(vararg releases: JSONObject): MemoryTransport {
    val apiReleases = JSONArray()
    val responses = mutableMapOf<String, ByteArray>()
    releases.forEach { release ->
        val releaseForList = JSONObject(release.toString())
        releaseForList.remove("assets")
        apiReleases.put(releaseForList)
        val releaseId = release.getLong("id")
        val attachments = release.optJSONArray("assets") ?: JSONArray()
        val url = "${GiteeReleaseSource.ATTACHMENTS_API_URL}/$releaseId/attach_files?page=1&per_page=100"
        responses[url] = attachments.toString().toByteArray()
    }
    responses[GiteeReleaseSource.API_URL] = apiReleases.toString().toByteArray()
    return MemoryTransport(responses)
}

internal fun expectUpdateError(
    code: String,
    block: () -> Unit,
) {
    assertEquals(code, assertThrows(UpdateException::class.java, block).code)
}

internal class MemoryTransport(
    private val contents: Map<String, ByteArray>,
) : UpdateTransport {
    val opened = mutableListOf<String>()
    var closed = 0

    override fun open(
        url: String,
        job: UpdateJob,
    ): UpdateResponse {
        job.check()
        opened.add(url)
        return UpdateResponse(ByteArrayInputStream(requireNotNull(contents[url]) { "Unexpected URL $url" })) { closed++ }
    }
}
