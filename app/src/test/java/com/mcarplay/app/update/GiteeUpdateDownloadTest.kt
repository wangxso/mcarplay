package com.mcarplay.app.update

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GiteeUpdateDownloadTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun downloadsGiteeArtifactThroughSharedChecksumAndCompatibilityVerification() {
        val bytes = "release-signed-apk-fixture".toByteArray()
        val tag = "v0.1.2"
        val apk = giteeAssetJson(tag, bytes = bytes)
        val checksumText = "${sha256(bytes)}  ${apk.getString("name")}\n"
        val checksum = giteeAssetJson(tag, "SHA256SUMS.txt", checksumText.toByteArray())
        val discovery =
            giteeDiscoveryTransport(
                giteeReleaseJson(tag).put(
                    "assets",
                    org.json
                        .JSONArray()
                        .put(apk)
                        .put(checksum),
                ),
            )
        val release = requireNotNull(GiteeReleaseSource(discovery).fetch(false, UpdateJob()))
        val transport =
            MemoryTransport(
                mapOf(
                    release.checksums!!.url to checksumText.toByteArray(),
                    release.apk.url to bytes,
                ),
            )

        val artifact = UpdateDownloader(transport).download(release, temporary.root, UpdateJob()) { _, _ -> }

        assertArrayEquals(bytes, artifact.file.readBytes())
        assertEquals(sha256(bytes), artifact.sha256)
        assertEquals(listOf(release.checksums.url, release.apk.url), transport.opened)
        UpdateDownloader.verifyHash(artifact.file, artifact.sha256, UpdateJob())
        ApkUpdateVerifier.requireCompatible(
            ApkIdentity("com.mcarplay.app", "0.1.2", release.version.versionCode, setOf("release-cert"), 31),
            ApkIdentity("com.mcarplay.app", "0.1.2", release.version.versionCode, setOf("release-cert"), 31),
            release.version,
            35,
        )
    }

    @Test
    fun giteeChecksumMismatchFailsClosedAndLeavesNoPartialOrTargetFile() {
        val bytes = "release-signed-apk-fixture".toByteArray()
        val tag = "v0.1.2"
        val apk = giteeAssetJson(tag, bytes = bytes)
        val checksumText = "${"0".repeat(64)}  ${apk.getString("name")}\n"
        val checksum = giteeAssetJson(tag, "SHA256SUMS.txt", checksumText.toByteArray())
        val release =
            requireNotNull(
                GiteeReleaseSource(
                    giteeDiscoveryTransport(
                        giteeReleaseJson(tag).put(
                            "assets",
                            org.json
                                .JSONArray()
                                .put(apk)
                                .put(checksum),
                        ),
                    ),
                ).fetch(false, UpdateJob()),
            )
        val transport =
            MemoryTransport(
                mapOf(
                    requireNotNull(release.checksums).url to checksumText.toByteArray(),
                    apk.getString("browser_download_url") to bytes,
                ),
            )

        expectUpdateError("CHECKSUM_MISMATCH") {
            UpdateDownloader(transport).download(release, temporary.root, UpdateJob()) { _, _ -> }
        }
        org.junit.Assert.assertTrue(
            temporary.root
                .listFiles()
                .orEmpty()
                .isEmpty(),
        )
    }
}
