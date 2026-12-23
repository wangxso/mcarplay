package com.mcarplay.app.update

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class GiteeReleaseSourceTest {
    @Test
    fun parsesGiteeAssetsAndSelectsHighestCanonicalTag() {
        val json =
            JSONArray()
                .put(giteeReleaseJson("v0.1.2-test.2"))
                .put(giteeReleaseJson("v0.1.2-test.10"))
                .put(giteeReleaseJson("v0.1.1"))
                .toString()
        val release = requireNotNull(sourceFor(json).fetch(true, UpdateJob()))
        assertEquals("v0.1.2-test.10", release.version.tag)
        assertEquals("Release v0.1.2-test.10", release.title)
        assertEquals("Release notes", release.notes)
        assertTrue(release.preview)
        assertEquals(ReleaseProvider.GITEE, release.provider)
        assertEquals("SHA256SUMS.txt", release.checksums?.name)
        assertNull(release.apk.sha256)
        assertEquals("https://gitee.com/wangxs12/mcarplay/releases/tag/v0.1.2-test.10", release.pageUrl)
    }

    @Test
    fun stableOnlySkipsPrereleasesAndTagControlsPreviewFlag() {
        val releases =
            JSONArray()
                .put(giteeReleaseJson("v0.1.2-test.10").put("prerelease", false))
                .put(giteeReleaseJson("v0.1.1").put("prerelease", false))
        assertEquals("v0.1.1", requireNotNull(sourceFor(releases.toString()).fetch(false, UpdateJob())).version.tag)
        assertNull(sourceFor(JSONArray().put(giteeReleaseJson()).toString()).fetch(false, UpdateJob()))
        assertTrue(
            requireNotNull(
                sourceFor(JSONArray().put(giteeReleaseJson().put("prerelease", false)).toString()).fetch(true, UpdateJob()),
            ).preview,
        )
    }

    @Test
    fun rejectsNoncanonicalTagsAmbiguousApksUntrustedUrlsAndMissingChecksums() {
        val malformedTag = giteeReleaseJson().put("tag_name", "0.1.2-test.1")
        assertNull(sourceFor(JSONArray().put(malformedTag).toString()).fetch(true, UpdateJob()))

        val ambiguous = giteeReleaseJson()
        ambiguous.getJSONArray("assets").put(giteeAssetJson("v0.1.2-test.1", "mcarplay-0.1.2-test.1.apk"))
        assertNull(sourceFor(JSONArray().put(ambiguous).toString()).fetch(true, UpdateJob()))

        val foreign = giteeReleaseJson()
        foreign.getJSONArray("assets").getJSONObject(0).put("browser_download_url", "https://attacker.invalid/mcarplay.apk")
        assertNull(sourceFor(JSONArray().put(foreign).toString()).fetch(true, UpdateJob()))

        val noChecksums = giteeReleaseJson()
        noChecksums.put("assets", JSONArray().put(giteeAssetJson("v0.1.2-test.1")))
        assertNull(sourceFor(JSONArray().put(noChecksums).toString()).fetch(true, UpdateJob()))
    }

    @Test
    fun sourceFetchUsesPublicV5EndpointAndSurfacesAnonymousApiErrors() {
        val transport = giteeDiscoveryTransport(giteeReleaseJson())
        assertEquals("v0.1.2-test.1", GiteeReleaseSource(transport).fetch(true, UpdateJob())?.version?.tag)
        assertEquals(
            listOf(
                GiteeReleaseSource.API_URL,
                "${GiteeReleaseSource.ATTACHMENTS_API_URL}/${giteeReleaseId("v0.1.2-test.1")}/attach_files?page=1&per_page=100",
            ),
            transport.opened,
        )
        val forbidden = UpdateTransport { _, _ -> throw UpdateException("GITEE_API_UNAVAILABLE", "Forbidden") }
        expectUpdateError("GITEE_API_UNAVAILABLE") { GiteeReleaseSource(forbidden).fetch(true, UpdateJob()) }
    }

    @Test
    fun stableOnlySearchPaginatesPastFirstPage() {
        val newestPage = JSONArray()
        repeat(GiteeReleaseSource.RELEASE_PAGE_SIZE) { index ->
            newestPage.put(giteeReleaseJson("v0.1.3-test.${index + 1}"))
        }
        val stable = giteeReleaseJson("v0.1.2")
        val secondPageUrl = GiteeReleaseSource.API_URL.replace("page=1&", "page=2&")
        val attachmentUrl =
            "${GiteeReleaseSource.ATTACHMENTS_API_URL}/${giteeReleaseId("v0.1.2")}/attach_files?page=1&per_page=100"
        val transport =
            MemoryTransport(
                mapOf(
                    GiteeReleaseSource.API_URL to newestPage.toString().toByteArray(),
                    secondPageUrl to JSONArray().put(stable).toString().toByteArray(),
                    attachmentUrl to stable.getJSONArray("assets").toString().toByteArray(),
                ),
            )

        val release = requireNotNull(GiteeReleaseSource(transport).fetch(false, UpdateJob()))

        assertEquals("v0.1.2", release.version.tag)
        assertTrue(transport.opened.contains(secondPageUrl))
    }

    @Test
    fun automaticFallsBackWhenNewestGiteeReleaseHasNoUsableApkInsteadOfReturningOlderRelease() {
        val newestWithoutAssets = giteeReleaseJson("v0.1.3").put("assets", JSONArray())
        val olderWithAssets = giteeReleaseJson("v0.1.2")
        val transport = giteeDiscoveryTransport(newestWithoutAssets, olderWithAssets)
        val githubRelease = testRelease()

        selector(GiteeReleaseSource(transport), StubSource(ReleaseProvider.GITHUB, result = githubRelease)).use { selector ->
            assertEquals(githubRelease, selector.fetch(UpdateChannel.AUTOMATIC, true, UpdateJob()))
        }

        assertEquals(
            listOf(
                GiteeReleaseSource.API_URL,
                "${GiteeReleaseSource.ATTACHMENTS_API_URL}/${giteeReleaseId("v0.1.3")}/attach_files?page=1&per_page=100",
            ),
            transport.opened,
        )
    }

    @Test
    fun automaticUsesGiteeFirstThenFallsBackForErrorsEmptyResponsesAndTimeouts() {
        val giteeRelease = testGiteeRelease()
        val githubRelease = testRelease()
        val successGitee = StubSource(ReleaseProvider.GITEE, result = giteeRelease)
        val githubTie = StubSource(ReleaseProvider.GITHUB, result = githubRelease)
        selector(successGitee, githubTie).use { selector ->
            assertEquals(giteeRelease, selector.fetch(UpdateChannel.AUTOMATIC, true, UpdateJob()))
            assertEquals(1, successGitee.calls)
            assertEquals(1, githubTie.calls)
        }

        val forbiddenGitee = StubSource(ReleaseProvider.GITEE, failure = UpdateException("GITEE_API_UNAVAILABLE", "Forbidden"))
        val githubFallback = StubSource(ReleaseProvider.GITHUB, result = githubRelease)
        selector(forbiddenGitee, githubFallback).use { selector ->
            assertEquals(githubRelease, selector.fetch(UpdateChannel.AUTOMATIC, true, UpdateJob()))
            assertEquals(1, forbiddenGitee.calls)
            assertEquals(1, githubFallback.calls)
        }

        val emptyGitee = StubSource(ReleaseProvider.GITEE)
        val emptyFallback = StubSource(ReleaseProvider.GITHUB, result = githubRelease)
        selector(emptyGitee, emptyFallback).use { selector ->
            assertEquals(githubRelease, selector.fetch(UpdateChannel.AUTOMATIC, true, UpdateJob()))
        }

        val slowGitee = StubSource(ReleaseProvider.GITEE, result = giteeRelease, delayMs = 500)
        val timeoutFallback = StubSource(ReleaseProvider.GITHUB, result = githubRelease)
        selector(slowGitee, timeoutFallback, timeoutMs = 25).use { selector ->
            assertEquals(githubRelease, selector.fetch(UpdateChannel.AUTOMATIC, true, UpdateJob()))
            assertEquals(1, timeoutFallback.calls)
            assertTrue(slowGitee.calls >= 1)
        }
    }

    @Test
    fun automaticChoosesNewerGithubReleaseWhenGiteeMirrorLags() {
        val olderGitee = requireNotNull(sourceFor(JSONArray().put(giteeReleaseJson("v0.1.1")).toString()).fetch(true, UpdateJob()))
        val newerGithub = testRelease()
        val gitee = StubSource(ReleaseProvider.GITEE, result = olderGitee)
        val github = StubSource(ReleaseProvider.GITHUB, result = newerGithub)

        selector(gitee, github).use { selector ->
            assertEquals(newerGithub, selector.fetch(UpdateChannel.AUTOMATIC, true, UpdateJob()))
            assertEquals(1, gitee.calls)
            assertEquals(1, github.calls)
        }
    }

    @Test
    fun automaticUsesGiteeWhenGithubComparisonExceedsTheShortWindow() {
        val giteeRelease = testGiteeRelease()
        val gitee = StubSource(ReleaseProvider.GITEE, result = giteeRelease)
        val slowGithub = StubSource(ReleaseProvider.GITHUB, result = testRelease(), delayMs = 1_000)
        selector(gitee, slowGithub, compareTimeoutMs = 25).use { selector ->
            val started = System.nanoTime()
            assertEquals(giteeRelease, selector.fetch(UpdateChannel.AUTOMATIC, true, UpdateJob()))
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue("elapsed=$elapsedMs", elapsedMs < 800)
            assertEquals(1, gitee.calls)
            assertTrue(slowGithub.calls <= 1)
        }
    }

    @Test
    fun automaticUsesGiteeWhenGithubComparisonFails() {
        val giteeRelease = testGiteeRelease()
        val gitee = StubSource(ReleaseProvider.GITEE, result = giteeRelease)
        val failingGithub = StubSource(ReleaseProvider.GITHUB, failure = UpdateException("HTTP_500", "boom"))
        selector(gitee, failingGithub).use { selector ->
            assertEquals(giteeRelease, selector.fetch(UpdateChannel.AUTOMATIC, true, UpdateJob()))
            assertEquals(1, gitee.calls)
            assertEquals(1, failingGithub.calls)
        }
    }

    @Test
    fun manuallySelectedSourceDoesNotFallback() {
        val gitee = StubSource(ReleaseProvider.GITEE, failure = UpdateException("GITEE_API_UNAVAILABLE", "Forbidden"))
        val github = StubSource(ReleaseProvider.GITHUB, result = testRelease())
        selector(gitee, github).use { selector ->
            expectUpdateError("GITEE_API_UNAVAILABLE") { selector.fetch(UpdateChannel.GITEE, true, UpdateJob()) }
            assertEquals(0, github.calls)
        }
    }

    @Test
    fun automaticGiteeFailureKeepsCancellationVisibleInsteadOfStartingFallback() {
        val gitee = StubSource(ReleaseProvider.GITEE, failure = UpdateException("GITEE_API_UNAVAILABLE", "Forbidden"))
        val github = StubSource(ReleaseProvider.GITHUB, result = testRelease())
        val job = UpdateJob().apply { cancel() }
        selector(gitee, github).use { selector ->
            expectUpdateError("CANCELLED") { selector.fetch(UpdateChannel.AUTOMATIC, true, job) }
            assertEquals(0, github.calls)
        }
    }

    private fun sourceFor(json: String): GiteeReleaseSource {
        val releases = JSONArray(json)
        val transport = giteeDiscoveryTransport(*(0 until releases.length()).mapNotNull { releases.optJSONObject(it) }.toTypedArray())
        return GiteeReleaseSource(transport)
    }

    private fun selector(
        gitee: ReleaseSource,
        github: ReleaseSource,
        timeoutMs: Long = 2_000,
        compareTimeoutMs: Long = 2_000,
    ): ReleaseSourceSelector =
        ReleaseSourceSelector(
            github = github,
            gitee = gitee,
            giteeTimeoutMs = timeoutMs,
            githubCompareTimeoutMs = compareTimeoutMs,
            executor =
                Executors.newFixedThreadPool(2) { runnable ->
                    Thread(runnable, "test-release-source").apply { isDaemon = true }
                },
        )

    private fun testGiteeRelease(): UpdateRelease =
        requireNotNull(sourceFor(JSONArray().put(giteeReleaseJson()).toString()).fetch(true, UpdateJob()))

    private class StubSource(
        override val provider: ReleaseProvider,
        private val result: UpdateRelease? = null,
        private val failure: Exception? = null,
        private val delayMs: Long = 0,
    ) : ReleaseSource {
        var calls = 0

        override fun fetch(
            includePreviews: Boolean,
            job: UpdateJob,
        ): UpdateRelease? {
            calls++
            if (delayMs > 0) TimeUnit.MILLISECONDS.sleep(delayMs)
            job.check()
            failure?.let { throw it }
            return result
        }

        override fun requireDownloadUrl(
            url: String,
            tag: String,
            name: String,
        ) = Unit

        override fun requireTransportUrl(url: String) = Unit
    }
}
