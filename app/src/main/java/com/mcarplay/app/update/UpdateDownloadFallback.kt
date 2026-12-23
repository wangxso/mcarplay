package com.mcarplay.app.update

import java.io.File

data class VerifiedReleaseDownload(
    val release: UpdateRelease,
    val artifact: DownloadedUpdate,
)

/** Retries a failed automatic Gitee download once from GitHub for integrity failures only. */
class UpdateDownloadFallback(
    private val github: ReleaseSource = GitHubReleaseSource(),
    private val downloader: UpdateDownloader = UpdateDownloader(),
) {
    fun downloadAndVerify(
        release: UpdateRelease,
        channel: UpdateChannel,
        includePreviews: Boolean,
        directory: File,
        job: UpdateJob,
        verify: (DownloadedUpdate, UpdateRelease, UpdateJob) -> Unit,
        progress: (Long, Long) -> Unit,
    ): VerifiedReleaseDownload {
        try {
            return VerifiedReleaseDownload(release, downloadAndVerifyOne(release, directory, job, verify, progress))
        } catch (error: Exception) {
            if (channel != UpdateChannel.AUTOMATIC ||
                release.provider != ReleaseProvider.GITEE ||
                (error as? UpdateException)?.code !in FALLBACK_CODES
            ) {
                throw error
            }
            job.check()
            val fallback = github.fetch(includePreviews, job) ?: throw error
            return VerifiedReleaseDownload(fallback, downloadAndVerifyOne(fallback, directory, job, verify, progress))
        }
    }

    private fun downloadAndVerifyOne(
        release: UpdateRelease,
        directory: File,
        job: UpdateJob,
        verify: (DownloadedUpdate, UpdateRelease, UpdateJob) -> Unit,
        progress: (Long, Long) -> Unit,
    ): DownloadedUpdate {
        val artifact = downloader.download(release, directory, job, progress)
        try {
            verify(artifact, release, job)
            return artifact
        } catch (error: Exception) {
            artifact.file.delete()
            throw error
        }
    }

    companion object {
        val FALLBACK_CODES =
            setOf(
                "MISSING_CHECKSUM",
                "CHECKSUM_MISMATCH",
                "VERSION_MISMATCH",
                "SIGNATURE_MISMATCH",
                "APK_TRUNCATED",
                "APK_SIZE",
            )
    }
}
