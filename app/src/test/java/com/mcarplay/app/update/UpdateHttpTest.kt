package com.mcarplay.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateHttpTest {
    @Test
    fun permitsOnlyFixedRepositoryAssetUrl() {
        val release = testRelease()
        GitHubReleaseSource().requireDownloadUrl(release.apk.url, release.version.tag, release.apk.name)
        listOf(
            release.apk.url.replace("https:", "http:"),
            release.apk.url.replace("github.com", "github.com.attacker.invalid"),
            release.apk.url.replace("github.com", "user@github.com"),
            release.apk.url.replace("github.com", "github.com:443"),
            release.apk.url + "?download=1",
            release.apk.url + "#fragment",
            release.apk.url.replace("wangxso", "other"),
            release.apk.url.replace("v0.1.2-test.1", "v0.1.1"),
        ).forEach { url ->
            expectUpdateError("UNTRUSTED_URL") { GitHubReleaseSource().requireDownloadUrl(url, release.version.tag, release.apk.name) }
        }
    }

    @Test
    fun redirectsAllowGithubAssetCdnButRejectHttpCredentialsAndForeignHosts() {
        listOf(
            "https://api.github.com/repos/wangxso/mcarplay/releases",
            "https://github.com/wangxso/mcarplay",
            "https://release-assets.githubusercontent.com/path?signature=example",
        ).forEach { GitHubReleaseSource().requireTransportUrl(it) }
        listOf(
            "http://github.com/x",
            "https://github.com:444/x",
            "https://user@github.com/x",
            "file:///tmp/app.apk",
            "https://githubusercontent.com/x",
            "https://github.com.attacker.invalid/x",
            "https://evilgithubusercontent.com/x",
            "https://release-assets.githubusercontent.com.attacker.invalid/x",
            "bad url",
        ).forEach { expectUpdateError("UNTRUSTED_REDIRECT") { GitHubReleaseSource().requireTransportUrl(it) } }
    }

    @Test
    fun giteeAcceptsOnlyRepositoryReleaseAssetsAndHttpsOnItsOwnHost() {
        val source = GiteeReleaseSource()
        val url = "https://gitee.com/wangxs12/mcarplay/releases/download/v0.1.2/mcarplay-0.1.2.apk"
        source.requireDownloadUrl(url, "v0.1.2", "mcarplay-0.1.2.apk")
        source.requireDownloadUrl("https://gitee.com/wangxs12/mcarplay/attach_files/12345/download", "v0.1.2", "mcarplay-0.1.2.apk")
        listOf(
            url.replace("https:", "http:"),
            url.replace("gitee.com", "gitee.com.attacker.invalid"),
            url.replace("gitee.com", "user@gitee.com"),
            url.replace("gitee.com", "gitee.com:443"),
            "$url?download=1",
            url.replace("wangxs12", "attacker"),
            url.replace("v0.1.2", "v0.1.1"),
        ).forEach { candidate ->
            expectUpdateError("UNTRUSTED_URL") { source.requireDownloadUrl(candidate, "v0.1.2", "mcarplay-0.1.2.apk") }
        }
    }

    @Test
    fun giteeTransportRejectsForeignRedirectsAndCredentials() {
        listOf(
            GiteeReleaseSource.API_URL,
            "https://gitee.com/wangxs12/mcarplay/attach_files/123/download?token=ephemeral",
            "https://foruda.gitee.com/8c4d/app.apk?signature=ephemeral",
        ).forEach { GiteeReleaseSource().requireTransportUrl(it) }
        listOf(
            "http://gitee.com/x",
            "https://gitee.com:444/x",
            "https://user@gitee.com/x",
            "https://gitee.com.attacker.invalid/x",
            "https://foruda.gitee.com.attacker.invalid/x",
            "https://sub.foruda.gitee.com/x",
            "https://evil.invalid/x",
            "file:///tmp/app.apk",
            "bad url",
        ).forEach { expectUpdateError("UNTRUSTED_REDIRECT") { GiteeReleaseSource().requireTransportUrl(it) } }
    }

    @Test
    fun giteeApiAndApkDownloadsUseSeparateTimeoutBudgets() {
        assertEquals(5_000, GiteeHttp.CONNECT_TIMEOUT_MS)
        assertEquals(5_000, GiteeHttp.READ_TIMEOUT_MS)
        assertEquals(10_000, GiteeDownloadHttp.CONNECT_TIMEOUT_MS)
        assertTrue(GiteeDownloadHttp.READ_TIMEOUT_MS >= 20_000)
    }

    @Test
    fun cancelledJobFailsBeforeAnyNetworkRequest() {
        val job = UpdateJob().apply { cancel() }
        assertTrue(job.isCancelled)
        expectUpdateError("CANCELLED") { GitHubHttp.open("https://api.github.com", job) }
    }

    @Test
    fun cancellationClosesRegisteredNetworkResourcesExactlyOnce() {
        val job = UpdateJob()
        var closes = 0
        val registration = job.onCancel { closes++ }
        job.cancel()
        job.cancel()
        assertEquals(1, closes)
        registration.close()

        var immediatelyClosed = false
        UpdateJob().apply {
            cancel()
            onCancel { immediatelyClosed = true }
        }
        assertTrue(immediatelyClosed)
    }

    @Test
    fun oneActiveJobAndOnlyItsOwnerCanReleaseIt() {
        val first = requireNotNull(UpdateJobs.acquire())
        try {
            assertNull(UpdateJobs.acquire())
            UpdateJobs.release(UpdateJob())
            assertNull(UpdateJobs.acquire())
        } finally {
            UpdateJobs.release(first)
        }
        val next = UpdateJobs.acquire()
        assertNotNull(next)
        if (next != null) UpdateJobs.release(next)
    }
}
