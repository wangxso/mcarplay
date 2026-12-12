package com.mcarplay.app.update

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubReleaseTest {
    @Test
    fun choosesHighestVersionRegardlessOfResponseOrder() {
        val json = JSONArray().put(releaseJson("v0.1.2-test.10")).put(releaseJson("v0.1.1")).put(releaseJson("v0.1.2-test.2"))
        assertEquals("v0.1.2-test.10", parse(json.toString(), true)?.version?.tag)
        assertEquals("v0.1.1", parse(json.toString(), false)?.version?.tag)
    }

    @Test
    fun stablePromotionWinsOverPreviewWithSameBase() {
        val json = JSONArray().put(releaseJson("v0.1.2-test.10")).put(releaseJson("v0.1.2"))
        assertEquals("v0.1.2", parse(json.toString(), true)?.version?.tag)
    }

    @Test
    fun ignoresDraftsAndNonCanonicalTags() {
        val json = JSONArray().put(releaseJson().put("draft", true)).put(releaseJson().put("tag_name", "0.1.2-test.1"))
        assertNull(parse(json.toString(), true))
    }

    @Test
    fun testTagIsPreviewEvenWhenApiFlagIsWrong() {
        val json = JSONArray().put(releaseJson().put("prerelease", false)).toString()
        assertNull(parse(json, false))
        assertTrue(requireNotNull(parse(json, true)).preview)
    }

    @Test
    fun rejectsMissingOrAmbiguousApks() {
        val json = releaseJson()
        val assets = json.getJSONArray("assets")
        assets.put(assetJson("v0.1.2-test.1", "mcarplay-0.1.2-test.1.apk"))
        assertNull(parse(JSONArray().put(json).toString(), true))
        json.put("assets", JSONArray())
        assertNull(parse(JSONArray().put(json).toString(), true))
    }

    @Test
    fun rejectsWrongRepositoryUnfinishedAssetsAndOversizeApks() {
        listOf(
            "browser_download_url" to "https://github.com/attacker/mcarplay/releases/download/v0.1.2-test.1/mcarplay-0.1.2.apk",
            "state" to "new",
            "size" to GitHubReleaseSource.MAX_APK_BYTES + 1,
            "size" to 0,
            "name" to "../mcarplay-0.1.2.apk",
        ).forEach { (field, value) ->
            val json = releaseJson()
            json.getJSONArray("assets").getJSONObject(0).put(field, value)
            assertNull("$field=$value", parse(JSONArray().put(json).toString(), true))
        }
    }

    @Test
    fun requiresDigestOrChecksumAsset() {
        val json = releaseJson()
        json.getJSONArray("assets").getJSONObject(0).remove("digest")
        assertNull(parse(JSONArray().put(json).toString(), true))
        json.getJSONArray("assets").put(assetJson("v0.1.2-test.1", "SHA256SUMS.txt"))
        assertEquals("SHA256SUMS.txt", parse(JSONArray().put(json).toString(), true)?.checksums?.name)
    }

    @Test
    fun derivesReleasePageAndBoundsNotesInsteadOfUsingUntrustedHtmlUrl() {
        val json = releaseJson().put("html_url", "https://attacker.invalid").put("body", "x".repeat(30_000))
        val release = requireNotNull(parse(JSONArray().put(json).toString(), true))
        assertEquals("https://github.com/wangxso/mcarplay/releases/tag/v0.1.2-test.1", release.pageUrl)
        assertEquals(24_000, release.notes.length)
    }

    @Test
    fun stableFetchUsesLatestEndpointRatherThanLimitedPreviewList() {
        val transport = MemoryTransport(mapOf(GitHubReleaseSource.STABLE_API_URL to releaseJson("v0.1.1").toString().toByteArray()))
        assertEquals("v0.1.1", GitHubReleaseSource(transport).fetch(false, UpdateJob())?.version?.tag)
        assertEquals(listOf(GitHubReleaseSource.STABLE_API_URL), transport.opened)
        assertEquals(1, transport.closed)
    }

    @Test
    fun previewFetchUsesListEndpoint() {
        val transport = MemoryTransport(mapOf(GitHubReleaseSource.API_URL to JSONArray().put(releaseJson()).toString().toByteArray()))
        assertEquals("v0.1.2-test.1", GitHubReleaseSource(transport).fetch(true, UpdateJob())?.version?.tag)
        assertEquals(listOf(GitHubReleaseSource.API_URL), transport.opened)
    }

    @Test
    fun noStableReleaseIsNormalButOtherHttpErrorsPropagate() {
        val missing = UpdateTransport { _, _ -> throw UpdateException("HTTP_404", "Not found") }
        assertNull(GitHubReleaseSource(missing).fetch(false, UpdateJob()))
        expectUpdateError("HTTP_404") { GitHubReleaseSource(missing).fetch(true, UpdateJob()) }
        val limited = UpdateTransport { _, _ -> throw UpdateException("RATE_LIMIT", "Rate limited") }
        expectUpdateError("RATE_LIMIT") { GitHubReleaseSource(limited).fetch(false, UpdateJob()) }
    }

    @Test
    fun checksumAcceptsTextBinaryAndRelativeFormats() {
        val hash = "A".repeat(64)
        listOf("$hash  mcarplay.apk", "$hash *mcarplay.apk", "$hash  ./mcarplay.apk\r\n").forEach {
            assertEquals(hash.lowercase(), ReleaseChecksum.checksumFor(it, "mcarplay.apk"))
        }
    }

    @Test
    fun checksumRejectsMissingDuplicateAndPathEntries() {
        val hash = "a".repeat(64)
        listOf("", "$hash  another.apk", "$hash  ../mcarplay.apk", "$hash  mcarplay.apk\n$hash  mcarplay.apk").forEach {
            expectUpdateError("MISSING_CHECKSUM") { ReleaseChecksum.checksumFor(it, "mcarplay.apk") }
        }
    }

    private fun parse(
        json: String,
        includePreviews: Boolean,
    ): UpdateRelease? {
        val endpoint = if (includePreviews) GitHubReleaseSource.API_URL else GitHubReleaseSource.STABLE_API_URL
        val response =
            if (includePreviews) {
                json.toByteArray()
            } else {
                val releases = JSONArray(json)
                val stable =
                    (0 until releases.length())
                        .mapNotNull { releases.optJSONObject(it) }
                        .firstOrNull { release ->
                            !release.optBoolean("prerelease") && !release.optString("tag_name").contains("-test.")
                        } ?: org.json.JSONObject()
                stable.toString().toByteArray()
            }
        return GitHubReleaseSource(MemoryTransport(mapOf(endpoint to response))).fetch(includePreviews, UpdateJob())
    }
}
