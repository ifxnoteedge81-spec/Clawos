package com.example.ota

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import androidx.core.content.FileProvider
import com.example.BuildConfig
import com.example.core.VaultManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

sealed class OtaStatus {
    data object Idle : OtaStatus()
    data object Checking : OtaStatus()
    data class UpToDate(val currentVersion: String) : OtaStatus()
    data class UpdateAvailable(
        val remoteVersion: String,
        val releaseNotes: String,
        val apkDownloadUrl: String,
        val assetSizeBytes: Long
    ) : OtaStatus()
    data class Downloading(val progressPercent: Int) : OtaStatus()
    data class ReadyToInstall(val apkFile: File, val remoteVersion: String) : OtaStatus()
    data class SignatureMismatch(
        val apkFile: File,
        val remoteVersion: String,
        val reason: String
    ) : OtaStatus()
    data class Error(val message: String) : OtaStatus()
}

class UpdateManager(
    private val context: Context,
    private val vaultManager: VaultManager
) {

    companion object {
        const val DEFAULT_GITHUB_REPO = "ifxnoteedge81-spec/Clawos"
        const val PREFERRED_APK_ASSET = "clawos-latest.apk"
        private const val MIN_VALID_APK_BYTES = 100_000L
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val _status = MutableStateFlow<OtaStatus>(OtaStatus.Idle)
    val status: StateFlow<OtaStatus> = _status.asStateFlow()

    fun canRequestPackageInstalls(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun buildInstallUnknownAppsIntent(): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun buildUninstallSelfIntent(): Intent {
        return Intent(Intent.ACTION_DELETE, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun buildAppDetailsIntent(): Intent {
        return Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun resolveTargetRepo(): String {
        val configured = vaultManager.profile.value.githubRepo
            .trim()
            .removePrefix("https://github.com/")
            .removePrefix("http://github.com/")
            .removeSuffix(".git")
            .trim('/')
        return if (configured.isBlank() || configured == "OWNER/REPO" || !configured.contains("/")) {
            DEFAULT_GITHUB_REPO
        } else {
            configured
        }
    }

    suspend fun checkForUpdate(): OtaStatus = withContext(Dispatchers.IO) {
        val repo = resolveTargetRepo()
        _status.value = OtaStatus.Checking

        val token = vaultManager.getGithubToken()
        val result = runCatching {
            val releaseJson = fetchLatestReleaseJson(repo, token)
            val tag = releaseJson.optString("tag_name").removePrefix("v").trim()
            val notes = releaseJson.optString("body", "New release available.").take(400)
            val assets = releaseJson.optJSONArray("assets")

            var preferredUrl = ""
            var preferredSize = 0L
            var fallbackUrl = ""
            var fallbackSize = 0L

            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    val name = asset.optString("name")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        val downloadUrl = if (token.isNotBlank()) {
                            asset.optString("url").ifBlank { asset.optString("browser_download_url") }
                        } else {
                            asset.optString("browser_download_url")
                        }
                        val size = asset.optLong("size", 0L)
                        if (name.equals(PREFERRED_APK_ASSET, ignoreCase = true)) {
                            preferredUrl = downloadUrl
                            preferredSize = size
                            break
                        } else if (fallbackUrl.isBlank()) {
                            fallbackUrl = downloadUrl
                            fallbackSize = size
                        }
                    }
                }
            }

            val finalUrl = preferredUrl.ifBlank { fallbackUrl }
            val finalSize = if (preferredUrl.isNotBlank()) preferredSize else fallbackSize
            if (finalUrl.isBlank()) {
                error("Latest release ($tag) in $repo has no .apk asset attached.")
            }

            if (isRemoteNewer(tag, BuildConfig.VERSION_NAME)) {
                OtaStatus.UpdateAvailable(tag, notes, finalUrl, finalSize)
            } else {
                OtaStatus.UpToDate(BuildConfig.VERSION_NAME)
            }
        }.getOrElse { ex ->
            OtaStatus.Error(ex.message ?: "Failed to check GitHub Releases for $repo.")
        }

        _status.value = result
        result
    }

    private fun fetchLatestReleaseJson(repo: String, token: String): JSONObject {
        val latestReq = buildGithubApiRequest(
            url = "https://api.github.com/repos/$repo/releases/latest",
            token = token
        )
        client.newCall(latestReq).execute().use { resp ->
            if (resp.isSuccessful) {
                return JSONObject(resp.body?.string().orEmpty())
            }
            if (resp.code != 404) {
                error("GitHub Releases API returned HTTP ${resp.code} for $repo.")
            }
        }

        val listReq = buildGithubApiRequest(
            url = "https://api.github.com/repos/$repo/releases?per_page=1",
            token = token
        )
        client.newCall(listReq).execute().use { resp ->
            if (!resp.isSuccessful) {
                if (resp.code == 404) {
                    error("No releases found for $repo (if private, add a GitHub PAT in Settings).")
                }
                error("GitHub Releases API returned HTTP ${resp.code} for $repo.")
            }
            val arr = JSONArray(resp.body?.string().orEmpty())
            if (arr.length() == 0) {
                error("No GitHub Releases published in $repo yet. Run the 'Build ClawOS APK' workflow first.")
            }
            return arr.getJSONObject(0)
        }
    }

    private fun buildGithubApiRequest(url: String, token: String): Request {
        return Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "ClawOS-OTA/${BuildConfig.VERSION_NAME}")
            .apply {
                if (token.isNotBlank()) {
                    header("Authorization", "Bearer $token")
                }
            }
            .build()
    }

    suspend fun downloadUpdate(update: OtaStatus.UpdateAvailable): OtaStatus =
        withContext(Dispatchers.IO) {
            _status.value = OtaStatus.Downloading(0)
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val outFile = File(updatesDir, "clawos-update.apk")
            if (outFile.exists()) {
                outFile.delete()
            }

            val reqBuilder = Request.Builder()
                .url(update.apkDownloadUrl)
                .header("User-Agent", "ClawOS-OTA/${BuildConfig.VERSION_NAME}")
            val token = vaultManager.getGithubToken()
            if (token.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer $token")
                if (update.apkDownloadUrl.contains("api.github.com/")) {
                    reqBuilder.header("Accept", "application/octet-stream")
                }
            }

            val result = runCatching {
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        error("APK download failed with HTTP ${resp.code}")
                    }
                    val body = resp.body ?: error("Empty download response")
                    val total = body.contentLength().takeIf { it > 0 } ?: update.assetSizeBytes.coerceAtLeast(1L)
                    body.byteStream().use { input ->
                        FileOutputStream(outFile).use { output ->
                            val buf = ByteArray(8192)
                            var copied = 0L
                            var read = input.read(buf)
                            while (read != -1) {
                                output.write(buf, 0, read)
                                copied += read
                                val pct = ((copied * 100L) / total).toInt().coerceIn(0, 100)
                                _status.value = OtaStatus.Downloading(pct)
                                read = input.read(buf)
                            }
                            output.flush()
                        }
                    }
                }

                validateApkAndSignatures(outFile, update.remoteVersion)
            }.getOrElse { ex ->
                OtaStatus.Error(ex.message ?: "APK download failed.")
            }

            _status.value = result
            result
        }

    private fun validateApkAndSignatures(apkFile: File, remoteVersion: String): OtaStatus {
        if (!apkFile.exists() || apkFile.length() < MIN_VALID_APK_BYTES) {
            error("Downloaded APK is incomplete (${apkFile.length()} bytes). Please retry download.")
        }
        val magic = ByteArray(2)
        FileInputStream(apkFile).use { fis ->
            if (fis.read(magic) < 2 || magic[0] != 'P'.code.toByte() || magic[1] != 'K'.code.toByte()) {
                error("Downloaded file is not a valid Android APK package.")
            }
        }

        val pm = context.packageManager
        val archiveInfo = getArchiveInfoCompat(pm, apkFile.absolutePath)
            ?: error("Android PackageManager could not parse the downloaded APK.")

        if (archiveInfo.packageName != context.packageName) {
            return OtaStatus.SignatureMismatch(
                apkFile = apkFile,
                remoteVersion = remoteVersion,
                reason = "Package ID mismatch (${archiveInfo.packageName} vs ${context.packageName}). Save APK to Downloads, uninstall old app, then install."
            )
        }

        val installedHashes = getInstalledSigningHashes(pm)
        val archiveHashes = extractSigningHashes(archiveInfo)

        if (installedHashes.isNotEmpty() && archiveHashes.isNotEmpty() &&
            installedHashes.intersect(archiveHashes).isEmpty()
        ) {
            return OtaStatus.SignatureMismatch(
                apkFile = apkFile,
                remoteVersion = remoteVersion,
                reason = "This new build uses a different signing certificate than your currently installed ClawOS. Android blocks overwriting across keys — save the APK to Downloads, tap Uninstall Old App, and install the new APK."
            )
        }

        return OtaStatus.ReadyToInstall(apkFile, remoteVersion)
    }

    @Suppress("DEPRECATION")
    private fun getArchiveInfoCompat(pm: PackageManager, path: String): PackageInfo? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(
                path,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNATURES)
        }
    }

    @Suppress("DEPRECATION")
    private fun getInstalledSigningHashes(pm: PackageManager): Set<String> {
        val info = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            }
        }.getOrNull() ?: return emptySet()
        return extractSigningHashes(info)
    }

    @Suppress("DEPRECATION")
    private fun extractSigningHashes(info: PackageInfo): Set<String> {
        val digest = MessageDigest.getInstance("SHA-256")
        val sigBytesList = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo
            val signers = signingInfo?.apkContentsSigners ?: signingInfo?.signingCertificateHistory
            signers?.map { it.toByteArray() }.orEmpty()
        } else {
            info.signatures?.map { it.toByteArray() }.orEmpty()
        }
        return sigBytesList.map { bytes ->
            digest.digest(bytes).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    suspend fun saveApkToPublicDownloads(apkFile: File, versionName: String): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                require(apkFile.exists()) { "Downloaded APK file no longer exists in cache." }
                val fileName = "ClawOS-v$versionName.apk"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                        put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val resolver = context.contentResolver
                    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: error("Could not create Downloads entry.")
                    resolver.openOutputStream(uri)?.use { out ->
                        FileInputStream(apkFile).use { input -> input.copyTo(out) }
                    } ?: error("Could not write APK to Downloads.")
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                } else {
                    @Suppress("DEPRECATION")
                    val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    downloadsDir.mkdirs()
                    val dest = File(downloadsDir, fileName)
                    apkFile.copyTo(dest, overwrite = true)
                }
                "Downloads/$fileName"
            }
        }

    fun launchInPlaceInstaller(apkFile: File): Result<Unit> = runCatching {
        if (!canRequestPackageInstalls()) {
            context.startActivity(buildInstallUnknownAppsIntent())
            error("Please allow 'Install unknown apps' for ClawOS and retry.")
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    private fun isRemoteNewer(remote: String, local: String): Boolean {
        val rParts = remote.split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val lParts = local.split(".").map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val l = lParts.getOrElse(i) { 0 }
            if (r > l) return true
            if (r < l) return false
        }
        return false
    }
}
