package com.example.wakeonlanhomephone

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/** A release that the updater selected from GitHub's `/releases/latest`. */
data class UpdateReleaseInfo(
    val tagName: String,
    val releaseNotes: String,
    val apkUrl: String,
    val apkSizeBytes: Long,
    val sha256Url: String?
)

/** Outcome of a single "check for updates" round trip. */
sealed class UpdateCheckResult {
    data class Available(val info: UpdateReleaseInfo) : UpdateCheckResult()
    data object UpToDate : UpdateCheckResult()
    data class Error(val message: String) : UpdateCheckResult()
}

/** Streaming progress of `downloadAndVerify`. */
sealed class DownloadProgress {
    data class Downloading(val bytesRead: Long, val totalBytes: Long) : DownloadProgress()
    data object Verifying : DownloadProgress()
    data class Ready(val apkFile: File) : DownloadProgress()
    data class Error(val message: String) : DownloadProgress()
}

/** Outcome of handing a verified APK to the system installer. */
sealed class InstallResult {
    data object Launched : InstallResult()
    data object PermissionRequired : InstallResult()
    data class Error(val message: String) : InstallResult()
}

class UpdateManager(context: Context) {

    /**
     * Never retain an Activity: downloads and install intents may outlive it.
     */
    private val appContext: Context = context.applicationContext

    private val localizedContext: Context
        get() = AppLocale.wrap(appContext)

    private val gson = Gson()

    companion object {
        private const val UPDATE_FILE_NAME = "wakeonlanhomephone_update.apk"
        private const val LATEST_RELEASE_URL =
            "https://api.github.com/repos/pinchiu/wake-on-lan-for-android/releases/latest"
        private const val MAX_REDIRECTS = 5
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val BUFFER_SIZE = 8 * 1024
        private const val MAX_CHECKSUM_BYTES = 64 * 1024
        private const val USER_AGENT = "wakeonlanhomephone-updater"

        private val SHA256_TOKEN = Regex("(?<![0-9a-fA-F])[0-9a-fA-F]{64}(?![0-9a-fA-F])")

        /**
         * Compare dotted numeric versions after removing a leading `v`/`V` and any
         * `-prerelease` / `+build` suffix. Missing segments count as zero.
         */
        internal fun isNewerVersion(latest: String, current: String): Boolean {
            val latestParts = parseVersion(latest)
            val currentParts = parseVersion(current)
            val size = maxOf(latestParts.size, currentParts.size)
            for (index in 0 until size) {
                val latestPart = latestParts.getOrElse(index) { 0 }
                val currentPart = currentParts.getOrElse(index) { 0 }
                if (latestPart > currentPart) return true
                if (latestPart < currentPart) return false
            }
            return false
        }

        private fun parseVersion(version: String): List<Int> {
            val cleaned = version.trim()
                .removePrefix("v")
                .removePrefix("V")
                .substringBefore('-')
                .substringBefore('+')
            if (cleaned.isEmpty()) return emptyList()
            return cleaned.split('.').map { it.toIntOrNull() ?: 0 }
        }

        /**
         * Only HTTPS URLs on GitHub-controlled hosts may be downloaded from.
         * `github.com`, any `*.github.com` (api/codeload/…) and any
         * `*.githubusercontent.com` (objects/release-assets/raw/…) are trusted.
         */
        internal fun isTrustedDownloadUrl(url: String): Boolean {
            val uri = try {
                java.net.URI(url.trim())
            } catch (_: Exception) {
                return false
            }
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            val host = uri.host?.lowercase(Locale.ROOT) ?: return false
            if (host.isEmpty()) return false
            return host == "github.com" ||
                host.endsWith(".github.com") ||
                host.endsWith(".githubusercontent.com")
        }

        /**
         * Extract the first 64-character hex token from a checksum file.
         * Accepts `sha256sum` output (`<64-hex>  file.apk`) and bare digests.
         * Returns the digest lowercased, or `null` when the text has no valid token.
         */
        internal fun parseSha256Text(raw: String): String? =
            SHA256_TOKEN.find(raw)?.value?.lowercase(Locale.ROOT)

        /**
         * Pick the matching APK plus its `<apk.name>.sha256` sibling.
         * Returns `null` when no APK matches; the checksum half is `null` when the
         * release did not publish one (callers must fail closed).
         */
        internal fun selectReleaseAssets(
            release: GithubRelease,
            apkMatcher: (String) -> Boolean
        ): Pair<GithubAsset, GithubAsset?>? {
            val assets = release.assets.orEmpty()
            val apk = assets.firstOrNull { asset ->
                asset.name.endsWith(".apk", ignoreCase = true) && apkMatcher(asset.name)
            } ?: return null
            val checksum = assets.firstOrNull { asset ->
                asset.name.equals("${apk.name}.sha256", ignoreCase = true)
            }
            return apk to checksum
        }

        /**
         * Stream [input] into [output] in 8 KB chunks while updating a SHA-256
         * digest, reporting `(bytesRead, totalBytes)` after every chunk.
         * Returns the lowercase 64-character hex digest.
         */
        internal fun copyAndHashSha256(
            input: InputStream,
            output: OutputStream,
            totalBytes: Long,
            onProgress: (Long, Long) -> Unit
        ): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(BUFFER_SIZE)
            var bytesRead = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                digest.update(buffer, 0, read)
                output.write(buffer, 0, read)
                bytesRead += read
                onProgress(bytesRead, totalBytes)
            }
            output.flush()
            return digest.digest().toHex()
        }

        private fun ByteArray.toHex(): String {
            val hex = CharArray(size * 2)
            val digits = "0123456789abcdef"
            for (index in indices) {
                val value = this[index].toInt() and 0xFF
                hex[index * 2] = digits[value ushr 4]
                hex[index * 2 + 1] = digits[value and 0x0F]
            }
            return String(hex)
        }
    }

    /** Fetch GitHub's latest release and decide whether it is newer than [currentVersion]. */
    suspend fun checkForUpdate(currentVersion: String): UpdateCheckResult =
        withContext(Dispatchers.IO) {
            try {
                val connection = openTrustedConnection(LATEST_RELEASE_URL)
                try {
                    if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                        return@withContext UpdateCheckResult.Error(
                            localizedContext.getString(
                                R.string.update_error_http,
                                connection.responseCode
                            )
                        )
                    }
                    val payload = connection.inputStream.bufferedReader().use { it.readText() }
                    val release = gson.fromJson(payload, GithubRelease::class.java)
                        ?: return@withContext UpdateCheckResult.Error(
                            localizedContext.getString(R.string.update_error_invalid_response)
                        )

                    if (!isNewerVersion(release.tagName, currentVersion)) {
                        return@withContext UpdateCheckResult.UpToDate
                    }

                    val assets = selectReleaseAssets(release) { name ->
                        name.contains("home-phone", ignoreCase = true)
                    } ?: return@withContext UpdateCheckResult.Error(
                        localizedContext.getString(R.string.update_error_no_asset)
                    )
                    val (apk, checksum) = assets
                    if (!isTrustedDownloadUrl(apk.downloadUrl)) {
                        return@withContext UpdateCheckResult.Error(
                            localizedContext.getString(R.string.update_error_untrusted_url)
                        )
                    }
                    UpdateCheckResult.Available(
                        UpdateReleaseInfo(
                            tagName = release.tagName,
                            releaseNotes = release.body.orEmpty(),
                            apkUrl = apk.downloadUrl,
                            apkSizeBytes = apk.size,
                            sha256Url = checksum?.downloadUrl
                        )
                    )
                } finally {
                    connection.disconnect()
                }
            } catch (e: Exception) {
                UpdateCheckResult.Error(
                    localizedContext.getString(
                        R.string.update_error_network,
                        e.message ?: e.javaClass.simpleName
                    )
                )
            }
        }

    /**
     * Download the APK and its `.sha256` sibling, verify the digest, and return the
     * verified file. Fails closed: missing/untrusted checksum URLs or a digest
     * mismatch delete the partial file and surface [DownloadProgress.Error].
     */
    suspend fun downloadAndVerify(
        info: UpdateReleaseInfo,
        onProgress: (DownloadProgress) -> Unit
    ): DownloadProgress = withContext(Dispatchers.IO) {
        val downloadDir = appContext.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)
        if (downloadDir == null) {
            val error = DownloadProgress.Error(
                localizedContext.getString(R.string.update_error_storage)
            )
            onProgress(error)
            return@withContext error
        }

        val target = File(downloadDir, UPDATE_FILE_NAME)
        val partial = File(downloadDir, "$UPDATE_FILE_NAME.part")
        partial.delete()

        var failure: DownloadProgress.Error? = null

        fun fail(message: String): DownloadProgress.Error {
            val error = DownloadProgress.Error(message)
            failure = error
            return error
        }

        try {
            val shaUrl = info.sha256Url
            if (shaUrl == null || !isTrustedDownloadUrl(shaUrl)) {
                val error = fail(localizedContext.getString(R.string.update_error_missing_checksum))
                onProgress(error)
                return@withContext error
            }
            if (!isTrustedDownloadUrl(info.apkUrl)) {
                val error = fail(localizedContext.getString(R.string.update_error_untrusted_url))
                onProgress(error)
                return@withContext error
            }

            val checksumText = try {
                readChecksum(shaUrl)
            } catch (e: ChecksumHttpException) {
                val error = fail(
                    localizedContext.getString(R.string.update_error_checksum_download, e.code)
                )
                onProgress(error)
                return@withContext error
            } catch (e: Exception) {
                val error = fail(
                    localizedContext.getString(
                        R.string.update_error_download,
                        e.message ?: e.javaClass.simpleName
                    )
                )
                onProgress(error)
                return@withContext error
            }

            val expectedDigest = parseSha256Text(checksumText)
            if (expectedDigest == null) {
                val error = fail(localizedContext.getString(R.string.update_error_checksum_invalid))
                onProgress(error)
                return@withContext error
            }

            val apkConnection = openTrustedConnection(info.apkUrl)
            try {
                if (apkConnection.responseCode != HttpURLConnection.HTTP_OK) {
                    val error = fail(
                        localizedContext.getString(
                            R.string.update_error_http,
                            apkConnection.responseCode
                        )
                    )
                    onProgress(error)
                    return@withContext error
                }

                val totalBytes = apkConnection.contentLengthLong
                    .takeIf { it > 0 } ?: info.apkSizeBytes
                val actualDigest = partial.outputStream().use { output ->
                    apkConnection.inputStream.use { input ->
                        copyAndHashSha256(input, output, totalBytes) { bytesRead, total ->
                            onProgress(DownloadProgress.Downloading(bytesRead, total))
                        }
                    }
                }

                onProgress(DownloadProgress.Verifying)

                if (!actualDigest.equals(expectedDigest, ignoreCase = true)) {
                    val error = fail(localizedContext.getString(R.string.update_error_checksum_mismatch))
                    onProgress(error)
                    return@withContext error
                }

                if (target.exists() && !target.delete()) {
                    val error = fail(localizedContext.getString(R.string.update_error_storage))
                    onProgress(error)
                    return@withContext error
                }
                if (!partial.renameTo(target)) {
                    val error = fail(localizedContext.getString(R.string.update_error_storage))
                    onProgress(error)
                    return@withContext error
                }

                val ready = DownloadProgress.Ready(target)
                onProgress(ready)
                ready
            } finally {
                apkConnection.disconnect()
            }
        } catch (e: Exception) {
            val error = fail(
                localizedContext.getString(
                    R.string.update_error_download,
                    e.message ?: e.javaClass.simpleName
                )
            )
            onProgress(error)
            error
        } finally {
            if (failure != null) {
                partial.delete()
            }
        }
    }

    /**
     * Launch the system installer for a verified APK. When the "install unknown
     * apps" permission is missing, opens the system settings page and returns
     * [InstallResult.PermissionRequired] so the caller can retry on resume.
     */
    fun installApk(apkFile: File): InstallResult {
        if (!canInstallPackages()) {
            return try {
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${appContext.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                appContext.startActivity(settingsIntent)
                InstallResult.PermissionRequired
            } catch (_: Exception) {
                InstallResult.Error(
                    localizedContext.getString(R.string.update_error_permission_settings)
                )
            }
        }

        if (!apkFile.exists()) {
            return InstallResult.Error(localizedContext.getString(R.string.update_error_file))
        }

        return try {
            val contentUri = FileProvider.getUriForFile(
                appContext,
                "${appContext.packageName}.provider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
            InstallResult.Launched
        } catch (_: Exception) {
            InstallResult.Error(
                localizedContext.getString(R.string.update_error_installer)
            )
        }
    }

    /** True when this app may launch the package installer. */
    fun canInstallPackages(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            appContext.packageManager.canRequestPackageInstalls()

    /** Error carrying the HTTP status of a failed `.sha256` fetch. */
    private class ChecksumHttpException(val code: Int) : IOException("HTTP $code")

    /** Read a bounded checksum file from a trusted GitHub URL. */
    private fun readChecksum(url: String): String {
        val connection = openTrustedConnection(url)
        try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                throw ChecksumHttpException(connection.responseCode)
            }
            return connection.inputStream.bufferedReader().use { reader ->
                val builder = StringBuilder()
                val buffer = CharArray(4 * 1024)
                while (builder.length < MAX_CHECKSUM_BYTES) {
                    val read = reader.read(buffer)
                    if (read < 0) break
                    builder.append(buffer, 0, read)
                }
                builder.toString()
            }
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Open an HTTPS connection to a trusted GitHub host, following redirects only
     * while every hop stays on a trusted HTTPS host.
     */
    private fun openTrustedConnection(url: String): HttpURLConnection {
        var current = url
        repeat(MAX_REDIRECTS + 1) {
            if (!isTrustedDownloadUrl(current)) {
                throw IOException(localizedContext.getString(R.string.update_error_untrusted_url))
            }
            val connection = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/vnd.github+json, application/octet-stream, text/plain, */*")
            }
            val code = connection.responseCode
            if (code in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("HTTP $code without a Location header")
                }
                current = URL(URL(current), location).toString()
            } else {
                return connection
            }
        }
        throw IOException("Too many redirects")
    }
}
