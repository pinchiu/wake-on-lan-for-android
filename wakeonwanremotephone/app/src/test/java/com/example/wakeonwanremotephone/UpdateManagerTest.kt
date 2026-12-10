package com.example.wakeonwanremotephone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

class UpdateManagerTest {

    // --- isNewerVersion -----------------------------------------------------

    @Test
    fun detectsNormalVersionUpgrades() {
        assertTrue(UpdateManager.isNewerVersion("1.8.0", "1.7.1"))
        assertTrue(UpdateManager.isNewerVersion("1.10.0", "1.9.9"))
        assertTrue(UpdateManager.isNewerVersion("2.0", "1.99.99"))
        assertTrue(UpdateManager.isNewerVersion("1.7.1.1", "1.7.1"))
    }

    @Test
    fun equalOrOlderVersionsAreNotNewer() {
        assertFalse(UpdateManager.isNewerVersion("1.7.1", "1.7.1"))
        assertFalse(UpdateManager.isNewerVersion("1.7.0", "1.7.1"))
        assertFalse(UpdateManager.isNewerVersion("1.7", "1.7.0"))
        assertFalse(UpdateManager.isNewerVersion("", "1.7.1"))
    }

    @Test
    fun stripsLeadingVPrefixAndBuildMetadata() {
        assertTrue(UpdateManager.isNewerVersion("V1.8.0", "1.7.1"))
        assertTrue(UpdateManager.isNewerVersion("v1.8.0", "1.7.1"))
        assertTrue(UpdateManager.isNewerVersion("1.8.0+build.42", "1.7.1"))
        assertFalse(UpdateManager.isNewerVersion("v1.7.1+hotfix", "1.7.1"))
    }

    @Test
    fun prereleaseSuffixIsIgnoredWhenComparingNumbers() {
        // A prerelease of the next version is still an upgrade over the current stable.
        assertTrue(UpdateManager.isNewerVersion("1.8.0-beta.1", "1.7.1"))
        // A prerelease of the same version is not newer than the stable release.
        assertFalse(UpdateManager.isNewerVersion("1.8.0-beta.1", "1.8.0"))
        assertFalse(UpdateManager.isNewerVersion("1.7.1-rc.1", "1.7.1"))
    }

    // --- isTrustedDownloadUrl ----------------------------------------------

    @Test
    fun allowsHttpsGithubOwnedHosts() {
        assertTrue(
            UpdateManager.isTrustedDownloadUrl(
                "https://github.com/pinchiu/wake-on-lan-for-android/releases/download/v1.9.0/wakeonwan-remote-phone.apk"
            )
        )
        assertTrue(
            UpdateManager.isTrustedDownloadUrl(
                "https://api.github.com/repos/pinchiu/wake-on-lan-for-android/releases/latest"
            )
        )
        assertTrue(
            UpdateManager.isTrustedDownloadUrl(
                "https://objects.githubusercontent.com/github-production-release-asset/1/2?X-Amz-Signature=abc"
            )
        )
        assertTrue(
            UpdateManager.isTrustedDownloadUrl(
                "https://release-assets.githubusercontent.com/github-production-release-asset/1/2"
            )
        )
        assertTrue(
            UpdateManager.isTrustedDownloadUrl(
                "https://codeload.github.com/pinchiu/wake-on-lan-for-android/zip/refs/heads/master"
            )
        )
        assertTrue(UpdateManager.isTrustedDownloadUrl("HTTPS://GitHub.com/x"))
    }

    @Test
    fun rejectsUntrustedOrNonHttpsDownloadUrls() {
        assertFalse(UpdateManager.isTrustedDownloadUrl("http://github.com/x"))
        assertFalse(UpdateManager.isTrustedDownloadUrl("ftp://github.com/x"))
        assertFalse(UpdateManager.isTrustedDownloadUrl("file:///tmp/x.apk"))
        assertFalse(UpdateManager.isTrustedDownloadUrl("https://evil.example/x"))
        assertFalse(UpdateManager.isTrustedDownloadUrl("https://evil.com/github.com/x"))
        assertFalse(UpdateManager.isTrustedDownloadUrl("https://github.com.evil.com/x"))
        assertFalse(UpdateManager.isTrustedDownloadUrl("https://evilgithub.com/x"))
        assertFalse(UpdateManager.isTrustedDownloadUrl("https://github.com@evil.com/x"))
        assertFalse(UpdateManager.isTrustedDownloadUrl("https:///no-host"))
        assertFalse(UpdateManager.isTrustedDownloadUrl(""))
        assertFalse(UpdateManager.isTrustedDownloadUrl("not a url"))
    }

    // --- parseSha256Text ----------------------------------------------------

    private val sampleHash =
        "A1B2C3D4E5F60718293A4B5C6D7E8F90112233445566778899AABBCCDDEEFF00"

    @Test
    fun parsesSha256FromSumFormatAndNormalizesCase() {
        assertEquals(
            sampleHash.lowercase(),
            UpdateManager.parseSha256Text("$sampleHash  wakeonwan-remote-phone.apk")
        )
        assertEquals(
            sampleHash.lowercase(),
            UpdateManager.parseSha256Text("  $sampleHash   wakeonwan-remote-phone.apk\n")
        )
        assertEquals(sampleHash.lowercase(), UpdateManager.parseSha256Text(sampleHash))
        assertEquals(sampleHash.lowercase(), UpdateManager.parseSha256Text("x=$sampleHash"))
    }

    @Test
    fun rejectsInvalidSha256Text() {
        assertNull(UpdateManager.parseSha256Text(""))
        assertNull(UpdateManager.parseSha256Text("not a checksum"))
        assertNull(UpdateManager.parseSha256Text(sampleHash.dropLast(1)))
        assertNull(UpdateManager.parseSha256Text("${sampleHash}0"))
        assertNull(UpdateManager.parseSha256Text("zz${sampleHash.drop(2)}"))
    }

    // --- selectReleaseAssets ------------------------------------------------

    private fun asset(
        name: String,
        url: String = "https://github.com/pinchiu/wake-on-lan-for-android/releases/download/v1.9.0/$name",
        size: Long = 1024L
    ) = GithubAsset(name = name, downloadUrl = url, size = size)

    private fun release(vararg assets: GithubAsset) = GithubRelease(
        tagName = "v1.9.0",
        name = "Remote Phone 1.9.0",
        body = "Release notes",
        assets = assets.toList()
    )

    @Test
    fun selectsMatchingApkAndItsChecksumAsset() {
        val apk = asset("wakeonwan-remote-phone.apk")
        val sha = asset("wakeonwan-remote-phone.apk.sha256")
        val selected = UpdateManager.selectReleaseAssets(
            release(asset("wakeonlan-home-phone.apk"), apk, sha)
        ) { it.contains("remote-phone", ignoreCase = true) }

        assertNotNull(selected)
        assertEquals(apk, selected!!.first)
        assertEquals(sha, selected.second)
    }

    @Test
    fun matchesChecksumAssetCaseInsensitively() {
        val apk = asset("wakeonwan-remote-phone.apk")
        val sha = asset("wakeonwan-remote-phone.APK.SHA256")
        val selected = UpdateManager.selectReleaseAssets(release(apk, sha)) { true }

        assertNotNull(selected)
        assertEquals(sha, selected!!.second)
    }

    @Test
    fun permitsReleaseWithoutChecksumButNeverWithoutApk() {
        val apk = asset("wakeonwan-remote-phone.apk")
        val selected = UpdateManager.selectReleaseAssets(release(apk)) { true }

        assertNotNull(selected)
        assertEquals(apk, selected!!.first)
        assertNull(selected.second)

        assertNull(
            UpdateManager.selectReleaseAssets(
                release(asset("wakeonlan-home-phone.apk"), asset("notes.txt"))
            ) { it.contains("remote-phone", ignoreCase = true) }
        )
        assertNull(UpdateManager.selectReleaseAssets(release()) { true })
    }

    @Test
    fun ignoresNonApkAssetsEvenWhenMatcherAgrees() {
        val selected = UpdateManager.selectReleaseAssets(
            release(asset("remote-phone.apk.sha256"), asset("remote-phone.zip"))
        ) { true }
        assertNull(selected)
    }

    // --- copyAndHashSha256 --------------------------------------------------

    @Test
    fun hashesKnownSha256VectorAndCopiesBytes() {
        val inputBytes = "abc".toByteArray(Charsets.UTF_8)
        val output = ByteArrayOutputStream()
        var lastRead = -1L
        var lastTotal = -1L

        val digest = UpdateManager.copyAndHashSha256(
            ByteArrayInputStream(inputBytes),
            output,
            inputBytes.size.toLong()
        ) { read, total ->
            lastRead = read
            lastTotal = total
        }

        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            digest
        )
        assertEquals("abc", String(output.toByteArray(), Charsets.UTF_8))
        assertEquals(3L, lastRead)
        assertEquals(3L, lastTotal)
    }

    @Test
    fun hashesEmptyInputToKnownVector() {
        val digest = UpdateManager.copyAndHashSha256(
            ByteArrayInputStream(ByteArray(0)),
            ByteArrayOutputStream(),
            0L
        ) { _, _ -> }

        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            digest
        )
    }

    @Test
    fun streamsMultipleChunksAndReportsMonotonicProgress() {
        val payload = ByteArray(20_000) { index -> (index % 251).toByte() }
        val output = ByteArrayOutputStream()
        val progress = mutableListOf<Pair<Long, Long>>()

        val digest = UpdateManager.copyAndHashSha256(
            ByteArrayInputStream(payload),
            output,
            payload.size.toLong()
        ) { read, total ->
            progress.add(read to total)
        }

        val expected = MessageDigest.getInstance("SHA-256")
            .digest(payload)
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }

        assertEquals(expected, digest)
        assertTrue(payload.contentEquals(output.toByteArray()))
        assertTrue(progress.size >= 3)
        assertTrue(progress.all { (read, total) -> total == payload.size.toLong() && read > 0 })
        assertTrue(progress.zipWithNext().all { (a, b) -> b.first > a.first })
        assertEquals(payload.size.toLong(), progress.last().first)
    }

    @Test
    fun digestDependsOnEveryByte() {
        fun digestOf(bytes: ByteArray): String = UpdateManager.copyAndHashSha256(
            ByteArrayInputStream(bytes),
            ByteArrayOutputStream(),
            bytes.size.toLong()
        ) { _, _ -> }

        val baseline = digestOf("abc".toByteArray(Charsets.UTF_8))
        val altered = digestOf("abd".toByteArray(Charsets.UTF_8))
        assertEquals(64, baseline.length)
        assertFalse(baseline == altered)
    }
}
