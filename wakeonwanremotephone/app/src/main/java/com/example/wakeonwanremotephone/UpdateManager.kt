package com.example.wakeonwanremotephone

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import retrofit2.Call
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.GET
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/**
 * Everything the update UI needs to describe one GitHub release.
 * [apkSizeBytes] is 0 when GitHub did not report a size.
 */
data class UpdateReleaseInfo(
    val tagName: String,
    val releaseNotes: String,
    val apkUrl: String,
    val apkSizeBytes: Long,
    val sha256Url: String?
)

sealed class UpdateCheckResult {
    data class Available(val info: UpdateReleaseInfo) : UpdateCheckResult()
    data object UpToDate : UpdateCheckResult()
    data class Error(val message: String) : UpdateCheckResult()
}

sealed class DownloadProgress {
    data class Downloading(val bytesRead: Long, val totalBytes: Long) : DownloadProgress()
    data object Verifying : DownloadProgress()
    data class Ready(val apkFile: File) : DownloadProgress()
    data class Error(val message: String) : DownloadProgress()
}

sealed class InstallResult {
    data object Launched : InstallResult()
    data object PermissionRequired : InstallResult()
    data class Error(val message: String) : InstallResult()
}

interface GithubService {
    @GET("releases/latest")
    fun getLatestRelease(): Call<GithubRelease>
}

class UpdateManager(context: Context) {

    /**
     * Never retain an Activity: download callbacks may outlive it.
     */
    private val appContext: Context = context.applicationContext

    private val localizedContext: Context
        get() = AppLocale.wrap(appContext)

    private val retrofit = Retrofit.Builder()
        .baseUrl("https://api.github.com/repos/pinchiu/wake-on-lan-for-android/")
        .addConverterFactory(GsonConverterFactory.create())
        .build()

    private val service = retrofit.create(GithubService::class.java)

    /**
     * Fetch the latest release, compare it with [currentVersion] and return the
     * APK plus its `.sha256` companion. Network and parsing failures are
     * reported as [UpdateCheckResult.Error]; a same-or-older release is
     * [UpdateCheckResult.UpToDate].
     */
    suspend fun checkForUpdate(currentVersion: String): UpdateCheckResult =
        withContext(Dispatchers.IO) {
            try {
                val response = service.getLatestRelease().execute()
                val release = response.body()
                if (!response.isSuccessful || release == null) {
                    return@withContext UpdateCheckResult.Error(
                        localizedContext.getString(R.string.update_check_failed)
                    )
                }
                if (!isNewerVersion(release.tagName, currentVersion)) {
                    return@withContext UpdateCheckResult.UpToDate
                }
                val assets = selectReleaseAssets(release) { name ->
                    name.contains("remote-phone", ignoreCase = true)
                } ?: return@withContext UpdateCheckResult.Error(
                    localizedContext.getString(R.string.update_release_assets_missing)
                )
                val apkAsset = assets.first
                UpdateCheckResult.Available(
                    UpdateReleaseInfo(
                        tagName = release.tagName,
                        releaseNotes = release.body.orEmpty(),
                        apkUrl = apkAsset.downloadUrl,
                        apkSizeBytes = apkAsset.size,
                        sha256Url = assets.second?.downloadUrl
                    )
                )
            } catch (_: Exception) {
                UpdateCheckResult.Error(
                    localizedContext.getString(R.string.update_check_failed)
                )
            }
        }

    /**
     * Download the APK while streaming a SHA-256 digest, compare it with the
     * published `<apk>.sha256` asset and only then expose the file as
     * [DownloadProgress.Ready]. Any missing checksum, untrusted host, network
     * failure or digest mismatch is fail-closed: the partial file is deleted.
     */
    suspend fun downloadAndVerify(
        info: UpdateReleaseInfo,
        onProgress: (DownloadProgress) -> Unit
    ): DownloadProgress = withContext(Dispatchers.IO) {
        if (!isTrustedDownloadUrl(info.apkUrl)) {
            return@withContext reportError(
                onProgress,
                localizedContext.getString(R.string.update_untrusted_url)
            )
        }
        val sha256Url = info.sha256Url
        if (sha256Url == null) {
            return@withContext reportError(
                onProgress,
                localizedContext.getString(R.string.update_checksum_missing)
            )
        }
        if (!isTrustedDownloadUrl(sha256Url)) {
            return@withContext reportError(
                onProgress,
                localizedContext.getString(R.string.update_untrusted_url)
            )
        }
        val downloadDir = appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: return@withContext reportError(
                onProgress,
                localizedContext.getString(R.string.update_download_failed)
            )
        if (!downloadDir.exists() && !downloadDir.mkdirs()) {
            return@withContext reportError(
                onProgress,
                localizedContext.getString(R.string.update_download_failed)
            )
        }

        val finalFile = File(downloadDir, UPDATE_FILE_NAME)
        val tempFile = File(downloadDir, "$UPDATE_FILE_NAME.part")
        if (finalFile.exists()) finalFile.delete()
        if (tempFile.exists()) tempFile.delete()

        try {
            val expectedDigest = downloadChecksum(sha256Url)
                ?: return@withContext reportError(
                    onProgress,
                    localizedContext.getString(R.string.update_verify_failed)
                )

            val connection = openTrustedConnection(info.apkUrl)
            try {
                val totalBytes = when {
                    info.apkSizeBytes > 0 -> info.apkSizeBytes
                    connection.contentLengthLong > 0 -> connection.contentLengthLong
                    else -> -1L
                }
                onProgress(DownloadProgress.Downloading(0L, totalBytes))

                val actualDigest = connection.inputStream.use { input ->
                    tempFile.outputStream().use { output ->
                        copyAndHashSha256(input, output, totalBytes) { bytesRead, total ->
                            onProgress(DownloadProgress.Downloading(bytesRead, total))
                        }
                    }
                }

                onProgress(DownloadProgress.Verifying)
                if (!actualDigest.equals(expectedDigest, ignoreCase = true)) {
                    tempFile.delete()
                    finalFile.delete()
                    return@withContext reportError(
                        onProgress,
                        localizedContext.getString(R.string.update_verify_failed)
                    )
                }

                if (finalFile.exists()) finalFile.delete()
                if (!tempFile.renameTo(finalFile)) {
                    tempFile.copyTo(finalFile, overwrite = true)
                    tempFile.delete()
                }
                if (!finalFile.exists()) {
                    tempFile.delete()
                    finalFile.delete()
                    return@withContext reportError(
                        onProgress,
                        localizedContext.getString(R.string.update_download_failed)
                    )
                }
                val ready = DownloadProgress.Ready(finalFile)
                onProgress(ready)
                ready
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            tempFile.delete()
            finalFile.delete()
            reportError(onProgress, localizedContext.getString(R.string.update_download_failed))
        }
    }

    /**
     * Launch the system installer for a verified APK. When the "install unknown
     * apps" permission is missing this opens the matching Settings page and
     * reports [InstallResult.PermissionRequired] so the caller can show a
     * dialog and retry from `ON_RESUME`.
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
                    localizedContext.getString(R.string.update_install_settings_failed)
                )
            }
        }

        if (!apkFile.exists()) {
            return InstallResult.Error(
                localizedContext.getString(R.string.update_installer_not_found)
            )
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
                localizedContext.getString(R.string.update_installer_not_found)
            )
        }
    }

    fun canInstallPackages(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            appContext.packageManager.canRequestPackageInstalls()

    private fun reportError(
        onProgress: (DownloadProgress) -> Unit,
        message: String
    ): DownloadProgress.Error {
        val error = DownloadProgress.Error(message)
        onProgress(error)
        return error
    }

    /**
     * Fetch and parse the `.sha256` asset. The body is tiny; anything larger
     * than [MAX_CHECKSUM_BYTES] is treated as hostile and rejected.
     */
    private fun downloadChecksum(url: String): String? {
        val connection = openTrustedConnection(url)
        return try {
            connection.inputStream.use { input ->
                val buffer = ByteArray(4 * 1024)
                val collected = ByteArrayOutputStream()
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_CHECKSUM_BYTES) return null
                    collected.write(buffer, 0, read)
                }
                parseSha256Text(String(collected.toByteArray(), Charsets.UTF_8))
            }
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Open [url] without automatic redirects and follow `Location` headers only
     * while the target stays on a trusted HTTPS GitHub host.
     */
    private fun openTrustedConnection(url: String): HttpURLConnection {
        var currentUrl = url
        var redirects = 0
        while (true) {
            if (!isTrustedDownloadUrl(currentUrl)) {
                throw IOException("Untrusted download host")
            }
            val connection = URL(currentUrl).openConnection() as? HttpURLConnection
                ?: throw IOException("Unsupported download URL")
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("User-Agent", UPDATE_USER_AGENT)
            connection.setRequestProperty("Accept", "application/octet-stream")

            val responseCode = connection.responseCode
            if (responseCode == HttpURLConnection.HTTP_OK) {
                return connection
            }
            if (responseCode in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location == null) {
                    throw IOException("Redirect without Location")
                }
                redirects += 1
                if (redirects > MAX_REDIRECTS) {
                    throw IOException("Too many redirects")
                }
                currentUrl = URI(currentUrl).resolve(location).toString()
                continue
            }
            connection.disconnect()
            throw IOException("Unexpected HTTP $responseCode")
        }
    }

    companion object {
        private const val UPDATE_FILE_NAME = "wakeonwanremotephone_update.apk"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 60_000
        private const val MAX_REDIRECTS = 5
        private const val MAX_CHECKSUM_BYTES = 8 * 1024
        private const val BUFFER_SIZE = 8 * 1024
        private const val UPDATE_USER_AGENT = "wakeonwanremotephone-updater"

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
         * Downloads are only allowed over HTTPS from GitHub-owned hosts; this
         * covers `github.com`, every `*.github.com` (API, codeload) and every
         * `*.githubusercontent.com` (release asset CDN).
         */
        internal fun isTrustedDownloadUrl(url: String): Boolean {
            val uri = try {
                URI(url.trim())
            } catch (_: Exception) {
                return false
            }
            if (uri.scheme?.lowercase(Locale.ROOT) != "https") return false
            val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
            if (host.isEmpty()) return false
            return host == "github.com" ||
                host.endsWith(".github.com") ||
                host.endsWith(".githubusercontent.com")
        }

        /**
         * Extract the first standalone 64-character hex token, supporting both
         * `sha256sum` output (`<hash>  file.apk`) and a bare digest. Returns the
         * digest in lowercase, or null when the text is not a valid checksum.
         */
        internal fun parseSha256Text(raw: String): String? {
            val match = SHA256_TOKEN.find(raw) ?: return null
            return match.value.lowercase(Locale.ROOT)
        }

        /**
         * Find the APK accepted by [apkMatcher] and its `<apk>.sha256`
         * companion. The checksum match is case-insensitive; the checksum asset
         * may be absent, in which case the download stage fails closed.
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
         * Stream [input] into [output] in 8 KB chunks, update a running SHA-256
         * digest and report bytes read. Streams are left open for the caller.
         * Returns the lowercase 64-character digest.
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
                output.write(buffer, 0, read)
                digest.update(buffer, 0, read)
                bytesRead += read
                onProgress(bytesRead, totalBytes)
            }
            output.flush()
            return digest.digest().joinToString("") { byte ->
                String.format(Locale.ROOT, "%02x", byte.toInt() and 0xFF)
            }
        }
    }
}
