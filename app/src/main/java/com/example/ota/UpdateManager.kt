package com.example.ota

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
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
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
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
    data class Error(val message: String) : OtaStatus()
}

class UpdateManager(
    private val context: Context,
    private val vaultManager: VaultManager
) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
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

    suspend fun checkForUpdate(): OtaStatus = withContext(Dispatchers.IO) {
        val repo = vaultManager.profile.value.githubRepo.trim()
        if (repo.isBlank() || repo == "OWNER/REPO" || !repo.contains("/")) {
            val err = OtaStatus.Error("Set a valid GitHub repository (owner/repo) in Settings first.")
            _status.value = err
            return@withContext err
        }

        _status.value = OtaStatus.Checking
        val apiUrl = "https://api.github.com/repos/$repo/releases/latest"
        val reqBuilder = Request.Builder()
            .url(apiUrl)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "ClawOS-OTA/${BuildConfig.VERSION_NAME}")

        val token = vaultManager.getGithubToken()
        if (token.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer $token")
        }

        val result = runCatching {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    error("GitHub Releases API returned HTTP ${resp.code}")
                }
                val body = resp.body?.string().orEmpty()
                val json = JSONObject(body)
                val tag = json.optString("tag_name").removePrefix("v").trim()
                val notes = json.optString("body", "New release available.").take(400)
                val assets = json.optJSONArray("assets")
                var apkUrl = ""
                var apkSize = 0L
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.getJSONObject(i)
                        val name = asset.optString("name")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkUrl = asset.optString("browser_download_url")
                            apkSize = asset.optLong("size", 0L)
                            break
                        }
                    }
                }
                if (apkUrl.isBlank()) {
                    error("Latest release ($tag) has no .apk asset attached.")
                }
                if (isRemoteNewer(tag, BuildConfig.VERSION_NAME)) {
                    OtaStatus.UpdateAvailable(tag, notes, apkUrl, apkSize)
                } else {
                    OtaStatus.UpToDate(BuildConfig.VERSION_NAME)
                }
            }
        }.getOrElse { ex ->
            OtaStatus.Error(ex.message ?: "Failed to check GitHub Releases.")
        }

        _status.value = result
        result
    }

    suspend fun downloadUpdate(update: OtaStatus.UpdateAvailable): OtaStatus =
        withContext(Dispatchers.IO) {
            _status.value = OtaStatus.Downloading(0)
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val outFile = File(updatesDir, "clawos-update.apk")

            val reqBuilder = Request.Builder()
                .url(update.apkDownloadUrl)
                .header("User-Agent", "ClawOS-OTA/${BuildConfig.VERSION_NAME}")
            val token = vaultManager.getGithubToken()
            if (token.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer $token")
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
                OtaStatus.ReadyToInstall(outFile, update.remoteVersion)
            }.getOrElse { ex ->
                OtaStatus.Error(ex.message ?: "APK download failed.")
            }

            _status.value = result
            result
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
