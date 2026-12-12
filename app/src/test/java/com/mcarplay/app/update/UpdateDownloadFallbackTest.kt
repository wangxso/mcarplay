package com.mcarplay.app.update

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateDownloadFallbackTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun automaticGiteeIntegrityFailuresRetryFromGithubOnce() {
        val bytes = "test apk".toByteArray()
        val validChecksums = "${sha256(bytes)}  mcarplay-0.1.2.apk\n".toByteArray()
        val invalidChecksums = "${"0".repeat(64)}  mcarplay-0.1.2.apk\n".toByteArray()
        val githubRelease = testRelease(bytes)
        val giteeWithChecksum = releaseFromGitee(validChecksums)
        val cases =
            listOf(
                "MISSING_CHECKSUM" to giteeWithChecksum.copy(apk = giteeWithChecksum.apk.copy(sha256 = null), checksums = null),
                "CHECKSUM_MISMATCH" to giteeWithChecksum,
                "VERSION_MISMATCH" to giteeWithChecksum,
                "SIGNATURE_MISMATCH" to giteeWithChecksum,
                "APK_TRUNCATED" to giteeWithChecksum,
                "APK_SIZE" to giteeWithChecksum,
            )

        for ((failureCode, giteeRelease) in cases) {
            val checksumBytes = if (failureCode == "CHECKSUM_MISMATCH") invalidChecksums else validChecksums
            val transport = downloadTransport(giteeRelease, githubRelease, bytes, checksumBytes)
            val github = StubReleaseSource(githubRelease)
            val fallback = UpdateDownloadFallback(github, UpdateDownloader(transport))
            val directory = temporary.newFolder(failureCode)
            val result =
                fallback.downloadAndVerify(
                    release = giteeRelease,
                    channel = UpdateChannel.AUTOMATIC,
                    includePreviews = true,
                    directory = directory,
                    job = UpdateJob(),
                    verify = { _, candidate, _ ->
                        if (candidate.provider == ReleaseProvider.GITEE &&
                            failureCode in setOf("VERSION_MISMATCH", "SIGNATURE_MISMATCH", "APK_TRUNCATED", "APK_SIZE")
                        ) {
                            throw UpdateException(failureCode, "Gitee verification failed")
                        }
                    },
                    progress = { _, _ -> },
                )

            assertEquals(ReleaseProvider.GITHUB, result.release.provider)
            assertTrue(result.artifact.file.isFile)
            assertEquals(1, github.calls)
            assertEquals(1, transport.opened.count { it == githubRelease.apk.url })
        }
    }

    @Test
    fun manuallySelectedGiteeDoesNotRetryFromGithubAfterChecksumFailure() {
        val bytes = "test apk".toByteArray()
        val giteeRelease = releaseFromGitee("${"0".repeat(64)}  mcarplay-0.1.2.apk\n".toByteArray())
        val githubRelease = testRelease(bytes)
        val github = StubReleaseSource(githubRelease)
        val transport = downloadTransport(giteeRelease, githubRelease, bytes, "${"0".repeat(64)}  mcarplay-0.1.2.apk\n".toByteArray())
        val fallback = UpdateDownloadFallback(github, UpdateDownloader(transport))

        expectUpdateError("CHECKSUM_MISMATCH") {
            fallback.downloadAndVerify(
                release = giteeRelease,
                channel = UpdateChannel.GITEE,
                includePreviews = true,
                directory = temporary.root,
                job = UpdateJob(),
                verify = { _, _, _ -> },
                progress = { _, _ -> },
            )
        }
        assertEquals(0, github.calls)
    }

    private fun releaseFromGitee(checksumBytes: ByteArray): UpdateRelease {
        val tag = "v0.1.2-test.1"
        val apk = giteeAssetJson(tag, bytes = "test apk".toByteArray())
        val checksum = giteeAssetJson(tag, "SHA256SUMS.txt", checksumBytes)
        val releaseJson = giteeReleaseJson(tag).put("assets", JSONArray().put(apk).put(checksum))
        return requireNotNull(GiteeReleaseSource(giteeDiscoveryTransport(releaseJson)).fetch(true, UpdateJob()))
    }

    private fun downloadTransport(
        giteeRelease: UpdateRelease,
        githubRelease: UpdateRelease,
        bytes: ByteArray,
        checksums: ByteArray,
    ): MemoryTransport {
        val files = mutableMapOf(giteeRelease.apk.url to bytes, githubRelease.apk.url to bytes)
        giteeRelease.checksums?.let { files[it.url] = checksums }
        return MemoryTransport(files)
    }

    private class StubReleaseSource(
        private val release: UpdateRelease,
    ) : ReleaseSource {
        override val provider: ReleaseProvider = ReleaseProvider.GITHUB
        var calls = 0

        override fun fetch(
            includePreviews: Boolean,
            job: UpdateJob,
        ): UpdateRelease {
            calls++
            job.check()
            return release
        }

        override fun requireDownloadUrl(
            url: String,
            tag: String,
            name: String,
        ) = Unit

        override fun requireTransportUrl(url: String) = Unit
    }
}
