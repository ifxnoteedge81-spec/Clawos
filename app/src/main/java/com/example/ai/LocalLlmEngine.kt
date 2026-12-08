package com.example.ai

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import android.util.Log
import com.example.core.VaultManager
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class LocalLlmModelSpec(
    val id: String,
    val displayName: String,
    val parameterLabel: String,
    val repoId: String,
    val fileName: String,
    val downloadUrl: String,
    val approxSizeLabel: String,
    val minExpectedBytes: Long,
    val isGated: Boolean = false
)

data class LocalLlmState(
    val modelReady: Boolean = false,
    val isLoading: Boolean = false,
    val isDownloading: Boolean = false,
    val isGenerating: Boolean = false,
    val downloadProgressPercent: Int = 0,
    val downloadedMb: Long = 0L,
    val totalMb: Long = 0L,
    val downloadSpeedMbps: Float = 0f,
    val freeStorageGb: Float = 0f,
    val hasPartialDownload: Boolean = false,
    val partialFileSummary: String = "",
    val activeBackend: String = "NONE",
    val loadedModelName: String = "",
    val modelPath: String = "",
    val statusMessage: String = "No on-device AI model loaded yet.",
    val lastError: String? = null
)

class LocalLlmEngine(
    private val context: Context,
    private val vaultManager: VaultManager
) {
    companion object {
        private const val TAG = "LocalLlmEngine"
        private const val MAX_RETRY_ATTEMPTS = 3

        val MODEL_CATALOG: List<LocalLlmModelSpec> = listOf(
            LocalLlmModelSpec(
                id = "qwen-25-15b",
                displayName = "Qwen 2.5 1.5B (Open, Fast)",
                parameterLabel = "1.5B Parameters",
                repoId = "litert-community/Qwen2.5-1.5B-Instruct",
                fileName = "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm",
                downloadUrl = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm?download=true",
                approxSizeLabel = "~1.6 GB",
                minExpectedBytes = 700_000_000L,
                isGated = false
            ),
            LocalLlmModelSpec(
                id = "deepseek-r1-15b",
                displayName = "DeepSeek-R1 1.5B (Open)",
                parameterLabel = "1.5B Parameters",
                repoId = "litert-community/DeepSeek-R1-Distill-Qwen-1.5B",
                fileName = "DeepSeek-R1-Distill-Qwen-1.5B_multi-prefill-seq_q8_ekv4096.litertlm",
                downloadUrl = "https://huggingface.co/litert-community/DeepSeek-R1-Distill-Qwen-1.5B/resolve/main/DeepSeek-R1-Distill-Qwen-1.5B_multi-prefill-seq_q8_ekv4096.litertlm?download=true",
                approxSizeLabel = "~1.7 GB",
                minExpectedBytes = 700_000_000L,
                isGated = false
            ),
            LocalLlmModelSpec(
                id = "qwen-3-06b",
                displayName = "Qwen 3 0.6B (Ultra-Fast)",
                parameterLabel = "0.6B Parameters",
                repoId = "litert-community/Qwen3-0.6B",
                fileName = "Qwen3-0.6B.litertlm",
                downloadUrl = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B.litertlm?download=true",
                approxSizeLabel = "~0.6 GB",
                minExpectedBytes = 250_000_000L,
                isGated = false
            ),
            LocalLlmModelSpec(
                id = "phi-4-mini",
                displayName = "Phi-4 Mini 3.8B (Open)",
                parameterLabel = "3.8B Parameters",
                repoId = "litert-community/Phi-4-mini-instruct",
                fileName = "Phi-4-mini-instruct_multi-prefill-seq_q8_ekv4096.litertlm",
                downloadUrl = "https://huggingface.co/litert-community/Phi-4-mini-instruct/resolve/main/Phi-4-mini-instruct_multi-prefill-seq_q8_ekv4096.litertlm?download=true",
                approxSizeLabel = "~3.9 GB",
                minExpectedBytes = 1_400_000_000L,
                isGated = false
            ),
            LocalLlmModelSpec(
                id = "gemma-4-e2b",
                displayName = "Gemma 4 E2B (HF Token)",
                parameterLabel = "2.3B Parameters",
                repoId = "litert-community/gemma-4-E2B-it-litert-lm",
                fileName = "gemma-4-E2B-it.litertlm",
                downloadUrl = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm?download=true",
                approxSizeLabel = "~2.6 GB",
                minExpectedBytes = 1_100_000_000L,
                isGated = true
            )
        )
    }

    private val engineExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ClawOS-LiteRT-LM").apply { isDaemon = true }
    }
    private val engineDispatcher = engineExecutor.asCoroutineDispatcher()
    private val engineScope = CoroutineScope(SupervisorJob() + engineDispatcher)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private val apiProbeClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val downloadClient = OkHttpClient.Builder()
        .connectTimeout(45, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private var engine: Engine? = null
    private var conversation: Conversation? = null
    private var activeSystemPromptHash: Int = 0
    private var downloadJob: Job? = null

    private val _state = MutableStateFlow(LocalLlmState())
    val state: StateFlow<LocalLlmState> = _state.asStateFlow()

    init {
        refreshStorageAndPartialState()
    }

    private fun modelsDir(): File = File(context.filesDir, "models").apply { mkdirs() }

    fun getModelCatalog(): List<LocalLlmModelSpec> = MODEL_CATALOG

    fun refreshStorageAndPartialState() {
        val dir = modelsDir()
        val freeBytes = runCatching { StatFs(dir.absolutePath).availableBytes }.getOrDefault(0L)
        val freeGb = freeBytes / (1024f * 1024f * 1024f)
        val partials = dir.listFiles { _, name -> name.endsWith(".part") }.orEmpty().filter { it.length() > 0L }
        val totalPartialMb = partials.sumOf { it.length() } / (1024L * 1024L)
        val summary = if (partials.isNotEmpty()) {
            "${partials.size} paused download (${totalPartialMb} MB saved — tap model to resume)"
        } else {
            ""
        }
        _state.update {
            it.copy(
                freeStorageGb = freeGb,
                hasPartialDownload = partials.isNotEmpty(),
                partialFileSummary = summary
            )
        }
    }

    fun clearPartialDownloads() {
        ioScope.launch {
            if (_state.value.isDownloading) return@launch
            modelsDir().listFiles { _, name -> name.endsWith(".part") }?.forEach {
                runCatching { it.delete() }
            }
            refreshStorageAndPartialState()
            _state.update {
                it.copy(
                    lastError = null,
                    statusMessage = "Cleared paused partial model files."
                )
            }
        }
    }

    fun preloadSavedModelIfPresent() {
        engineScope.launch {
            val savedPath = vaultManager.getLocalModelPath()
            val candidateFile = when {
                savedPath.isNotBlank() && File(savedPath).exists() -> File(savedPath)
                else -> {
                    val catalogHit = MODEL_CATALOG
                        .map { File(modelsDir(), it.fileName) }
                        .firstOrNull { it.exists() && it.length() >= 25_000_000L }
                    catalogHit ?: modelsDir()
                        .listFiles { _, name -> name.endsWith(".litertlm", ignoreCase = true) }
                        ?.firstOrNull { it.exists() && it.length() >= 25_000_000L }
                }
            }
            if (candidateFile != null && candidateFile.exists() && candidateFile.length() >= 25_000_000L) {
                val label = MODEL_CATALOG.firstOrNull { candidateFile.name == it.fileName }?.displayName
                    ?: candidateFile.nameWithoutExtension
                loadModelInternal(candidateFile.absolutePath, label, preferGpu = true)
            }
            refreshStorageAndPartialState()
        }
    }

    fun loadSavedOrDetectedModel() {
        preloadSavedModelIfPresent()
    }

    fun downloadModel(spec: LocalLlmModelSpec) {
        if (_state.value.isDownloading) return
        downloadJob = ioScope.launch {
            val hfToken = vaultManager.getHuggingFaceToken()
            val dir = modelsDir()
            refreshStorageAndPartialState()

            // Quick storage sanity check before starting network download
            val freeBytes = runCatching { StatFs(dir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
            if (freeBytes < 550_000_000L) {
                val freeMb = freeBytes / (1024L * 1024L)
                _state.update {
                    it.copy(
                        isDownloading = false,
                        lastError = "Low storage: only $freeMb MB free. Free up 1–2 GB before downloading.",
                        statusMessage = "Download blocked: low phone storage ($freeMb MB free)."
                    )
                }
                return@launch
            }

            if (spec.isGated && hfToken.isBlank()) {
                _state.update {
                    it.copy(
                        isDownloading = false,
                        lastError = "${spec.displayName} is gated on HuggingFace. Use an Open model (Qwen 2.5 / DeepSeek / Qwen 3) OR paste your HuggingFace Read Token above.",
                        statusMessage = "HuggingFace Read Token needed for ${spec.displayName}."
                    )
                }
                return@launch
            }

            _state.update {
                it.copy(
                    isDownloading = true,
                    downloadProgressPercent = 0,
                    downloadSpeedMbps = 0f,
                    lastError = null,
                    statusMessage = "Resolving live file on HuggingFace for ${spec.displayName}..."
                )
            }

            // Resolve live filename from HuggingFace tree API so renamed quant files never 404
            val (resolvedFileName, resolvedUrl) = resolveLiveRepoModelFile(spec, hfToken)
            val destFile = File(dir, resolvedFileName)
            val tempFile = File(dir, "$resolvedFileName.part")

            try {
                if (destFile.exists() && destFile.length() >= 100_000_000L) {
                    _state.update {
                        it.copy(
                            isDownloading = false,
                            downloadProgressPercent = 100,
                            statusMessage = "${spec.displayName} already on device. Initializing..."
                        )
                    }
                    vaultManager.saveLocalModelPath(destFile.absolutePath)
                    vaultManager.saveLocalModelId(spec.id)
                    engineScope.launch {
                        loadModelInternal(destFile.absolutePath, spec.displayName, preferGpu = true)
                    }
                    return@launch
                }

                var attempt = 1
                while (true) {
                    try {
                        executeResumableDownloadAttempt(
                            spec = spec,
                            resolvedUrl = resolvedUrl,
                            resolvedFileName = resolvedFileName,
                            tempFile = tempFile,
                            hfToken = hfToken
                        )
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val isRetryable = (e is SocketTimeoutException || e is IOException) && attempt < MAX_RETRY_ATTEMPTS
                        if (!isRetryable) throw e
                        val resumeMb = tempFile.length() / (1024L * 1024L)
                        _state.update {
                            it.copy(
                                statusMessage = "Connection hiccup at ${resumeMb} MB — auto-resuming (${attempt}/${MAX_RETRY_ATTEMPTS - 1})..."
                            )
                        }
                        delay(1600L * attempt)
                        attempt++
                    }
                }

                val finalSize = tempFile.length()
                require(finalSize >= 50_000_000L && (spec.minExpectedBytes <= 0L || finalSize >= spec.minExpectedBytes / 3L)) {
                    "Downloaded file is incomplete (${finalSize / (1024 * 1024)} MB). Tap download again to resume."
                }
                if (destFile.exists()) destFile.delete()
                check(tempFile.renameTo(destFile)) { "Failed to finalize downloaded model file." }

                vaultManager.saveLocalModelPath(destFile.absolutePath)
                vaultManager.saveLocalModelId(spec.id)
                refreshStorageAndPartialState()
                _state.update {
                    it.copy(
                        isDownloading = false,
                        downloadProgressPercent = 100,
                        downloadedMb = finalSize / (1024L * 1024L),
                        totalMb = finalSize / (1024L * 1024L),
                        downloadSpeedMbps = 0f,
                        statusMessage = "Downloaded ${spec.displayName}. Loading into neural engine..."
                    )
                }
                engineScope.launch {
                    loadModelInternal(destFile.absolutePath, spec.displayName, preferGpu = true)
                }
            } catch (e: CancellationException) {
                // Keep .part file so user can resume cleanly!
                refreshStorageAndPartialState()
                val savedMb = tempFile.length() / (1024L * 1024L)
                _state.update {
                    it.copy(
                        isDownloading = false,
                        downloadSpeedMbps = 0f,
                        statusMessage = if (savedMb > 0L) {
                            "Download paused at ${savedMb} MB (tap model to resume)."
                        } else {
                            "Model download cancelled."
                        }
                    )
                }
                throw e
            } catch (e: Exception) {
                // Preserve .part file on network/timeout errors so next attempt resumes!
                refreshStorageAndPartialState()
                val savedMb = tempFile.length() / (1024L * 1024L)
                val friendlyErr = buildFriendlyDownloadError(e, spec, savedMb)
                Log.e(TAG, "Model download failed for ${spec.repoId}", e)
                _state.update {
                    it.copy(
                        isDownloading = false,
                        downloadSpeedMbps = 0f,
                        lastError = friendlyErr,
                        statusMessage = if (savedMb > 0L) {
                            "Paused at ${savedMb} MB — tap again to resume."
                        } else {
                            "Download failed: $friendlyErr"
                        }
                    )
                }
            }
        }
    }

    private fun resolveLiveRepoModelFile(
        spec: LocalLlmModelSpec,
        hfToken: String
    ): Pair<String, String> {
        val treeUrl = "https://huggingface.co/api/models/${spec.repoId}/tree/main"
        val req = Request.Builder()
            .url(treeUrl)
            .header("User-Agent", "ClawOS-Android/1.0")
            .apply {
                if (hfToken.isNotBlank()) header("Authorization", "Bearer $hfToken")
            }
            .build()

        val resolvedName = runCatching {
            apiProbeClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val raw = resp.body?.string().orEmpty()
                val arr = JSONArray(raw)
                val litertFiles = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val path = obj.optString("path").trim()
                    if (path.endsWith(".litertlm", ignoreCase = true) && !path.contains("/")) {
                        litertFiles.add(path)
                    }
                }
                if (litertFiles.isEmpty()) return@use null
                if (litertFiles.contains(spec.fileName)) return@use spec.fileName

                val androidFiles = litertFiles.filterNot { name ->
                    val l = name.lowercase()
                    l.contains(".ios.") || l.contains(".web.") || l.contains(".macos.") || l.contains("_npu")
                }.ifEmpty { litertFiles }

                androidFiles.firstOrNull { it.contains("multi-prefill", ignoreCase = true) }
                    ?: androidFiles.firstOrNull { it.contains("ekv", ignoreCase = true) }
                    ?: androidFiles.first()
            }
        }.getOrNull()

        val chosenFile = resolvedName ?: spec.fileName
        val url = "https://huggingface.co/${spec.repoId}/resolve/main/$chosenFile?download=true"
        return chosenFile to url
    }

    private fun executeResumableDownloadAttempt(
        spec: LocalLlmModelSpec,
        resolvedUrl: String,
        resolvedFileName: String,
        tempFile: File,
        hfToken: String
    ) {
        var existingBytes = if (tempFile.exists()) tempFile.length() else 0L
        val reqBuilder = Request.Builder()
            .url(resolvedUrl)
            .header("User-Agent", "ClawOS-Android/1.0")
            .header("Accept-Encoding", "identity")
        if (hfToken.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer $hfToken")
        }
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
        }

        downloadClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (resp.code == 416) {
                // Requested range unsatisfiable — file may already be full or stale; restart cleanly
                tempFile.delete()
                existingBytes = 0L
                error("Server rejected byte range (416). Restarting fresh on retry.")
            }
            if (resp.code == 401 || resp.code == 403) {
                error("HTTP ${resp.code}: Access denied. This model requires a valid HuggingFace Read Token + accepted license on huggingface.co/${spec.repoId}.")
            }
            if (resp.code == 404) {
                error("HTTP 404: Model file '$resolvedFileName' not found in ${spec.repoId}.")
            }
            if (!resp.isSuccessful) {
                error("HTTP ${resp.code} while downloading $resolvedFileName")
            }

            val body = resp.body ?: error("Empty download response body.")
            val isPartial = resp.code == 206
            if (!isPartial && existingBytes > 0L) {
                // Server ignored Range and returned full 200 OK
                existingBytes = 0L
            }

            val contentRangeTotal = parseTotalFromContentRange(resp.header("Content-Range"))
            val contentLen = body.contentLength()
            val totalBytes = when {
                contentRangeTotal > 0L -> contentRangeTotal
                contentLen > 0L -> existingBytes + contentLen
                else -> 0L
            }
            val totalMb = if (totalBytes > 0L) totalBytes / (1024L * 1024L) else 0L
            var downloaded = existingBytes
            var windowBytes = 0L
            var windowStartMs = System.currentTimeMillis()
            var lastUiUpdateMs = 0L

            body.byteStream().use { input ->
                FileOutputStream(tempFile, isPartial).use { output ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        output.write(buf, 0, read)
                        downloaded += read
                        windowBytes += read
                        val now = System.currentTimeMillis()
                        if (now - lastUiUpdateMs > 300L) {
                            val elapsedSec = ((now - windowStartMs).coerceAtLeast(1L)) / 1000f
                            val mbPerSec = (windowBytes / (1024f * 1024f)) / elapsedSec
                            if (now - windowStartMs > 2000L) {
                                windowBytes = 0L
                                windowStartMs = now
                            }
                            lastUiUpdateMs = now
                            val pct = if (totalBytes > 0L) {
                                ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
                            } else 0
                            val dlMb = downloaded / (1024L * 1024L)
                            _state.update {
                                it.copy(
                                    downloadProgressPercent = pct,
                                    downloadedMb = dlMb,
                                    totalMb = totalMb,
                                    downloadSpeedMbps = mbPerSec,
                                    statusMessage = buildString {
                                        append("Downloading ${spec.displayName}: $dlMb MB")
                                        if (totalMb > 0L) append(" / $totalMb MB ($pct%)")
                                        append(" • ${String.format("%.1f", mbPerSec)} MB/s")
                                    }
                                )
                            }
                        }
                    }
                    output.flush()
                }
            }
        }
    }

    private fun parseTotalFromContentRange(header: String?): Long {
        if (header.isNullOrBlank()) return -1L
        val totalStr = header.substringAfterLast('/', "").trim()
        return totalStr.toLongOrNull() ?: -1L
    }

    private fun buildFriendlyDownloadError(e: Exception, spec: LocalLlmModelSpec, savedMb: Long): String {
        val msg = e.localizedMessage ?: e.javaClass.simpleName
        return when {
            e is SocketTimeoutException || msg.contains("timeout", ignoreCase = true) ->
                "Network timed out${if (savedMb > 0L) " (saved ${savedMb} MB — tap model to resume)" else ""}. Check Wi-Fi/Data stability."
            msg.contains("401") || msg.contains("403") ->
                "Access blocked (HTTP 401/403). Choose an Open model (Qwen 2.5 / DeepSeek / Qwen 3) or add an HF Token for ${spec.displayName}."
            else -> msg
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
    }

    fun importModelFromUri(uri: Uri) {
        if (_state.value.isDownloading) return
        ioScope.launch {
            _state.update {
                it.copy(
                    isDownloading = true,
                    downloadProgressPercent = 0,
                    lastError = null,
                    statusMessage = "Importing .litertlm model file into ClawOS..."
                )
            }
            val fileName = resolveFileName(uri).ifBlank { "custom_model_${System.currentTimeMillis()}.litertlm" }
            val destFile = File(modelsDir(), fileName)
            val tempFile = File(modelsDir(), "$fileName.part")
            try {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buf = ByteArray(128 * 1024)
                        var copied = 0L
                        var lastUiMs = 0L
                        while (true) {
                            val read = input.read(buf)
                            if (read < 0) break
                            output.write(buf, 0, read)
                            copied += read
                            val now = System.currentTimeMillis()
                            if (now - lastUiMs > 250L) {
                                lastUiMs = now
                                _state.update {
                                    it.copy(
                                        downloadedMb = copied / (1024L * 1024L),
                                        statusMessage = "Copying $fileName (${copied / (1024L * 1024L)} MB)..."
                                    )
                                }
                            }
                        }
                        output.flush()
                    }
                } ?: error("Cannot read selected file.")

                require(tempFile.length() >= 25_000_000L) {
                    "File too small (${tempFile.length() / 1024} KB). Select a real .litertlm model file."
                }
                if (destFile.exists()) destFile.delete()
                check(tempFile.renameTo(destFile)) { "Could not store imported model." }

                vaultManager.saveLocalModelPath(destFile.absolutePath)
                vaultManager.saveLocalModelId(fileName)
                refreshStorageAndPartialState()
                _state.update {
                    it.copy(
                        isDownloading = false,
                        downloadProgressPercent = 100,
                        statusMessage = "Imported $fileName. Initializing on-device LLM..."
                    )
                }
                engineScope.launch {
                    loadModelInternal(destFile.absolutePath, destFile.nameWithoutExtension, preferGpu = true)
                }
            } catch (e: Exception) {
                tempFile.delete()
                Log.e(TAG, "Import failed", e)
                _state.update {
                    it.copy(
                        isDownloading = false,
                        lastError = e.localizedMessage ?: "Import failed",
                        statusMessage = "Import failed: ${e.localizedMessage}"
                    )
                }
            }
        }
    }

    private suspend fun loadModelInternal(
        modelPath: String,
        modelDisplayName: String,
        preferGpu: Boolean
    ) {
        mutex.withLock {
            if (engine?.engineConfig?.modelPath == modelPath && _state.value.modelReady) {
                return
            }
            releaseInternal()

            val file = File(modelPath)
            if (!file.exists() || file.length() < 10_000_000L) {
                _state.update {
                    it.copy(
                        modelReady = false,
                        isLoading = false,
                        lastError = "Model file missing or corrupted at $modelPath",
                        statusMessage = "Model file not found on disk."
                    )
                }
                return
            }

            _state.update {
                it.copy(
                    isLoading = true,
                    lastError = null,
                    modelPath = modelPath,
                    loadedModelName = modelDisplayName,
                    statusMessage = "Initializing $modelDisplayName on device..."
                )
            }

            val backendsToTry = if (preferGpu) {
                listOf("GPU" to Backend.GPU(), "CPU" to Backend.CPU())
            } else {
                listOf("CPU" to Backend.CPU())
            }

            var lastErr: Throwable? = null
            for ((backendName, backendObj) in backendsToTry) {
                try {
                    val config = EngineConfig(
                        modelPath = modelPath,
                        backend = backendObj,
                        cacheDir = context.cacheDir.path
                    )
                    val initializedEngine = Engine(config).also { it.initialize() }
                    engine = initializedEngine
                    val defaultSys = "You are ClawOS, a helpful offline personal assistant. Reply concisely and naturally."
                    activeSystemPromptHash = defaultSys.hashCode()
                    conversation = initializedEngine.createConversation(
                        ConversationConfig(
                            systemInstruction = Contents.of(defaultSys),
                            samplerConfig = SamplerConfig(topK = 12, topP = 0.92, temperature = 0.6)
                        )
                    )
                    _state.update {
                        it.copy(
                            modelReady = true,
                            isLoading = false,
                            activeBackend = backendName,
                            loadedModelName = modelDisplayName,
                            modelPath = modelPath,
                            lastError = null,
                            statusMessage = "$modelDisplayName Ready ($backendName)"
                        )
                    }
                    return
                } catch (e: Exception) {
                    Log.w(TAG, "LiteRT-LM $backendName init failed for $modelPath", e)
                    lastErr = e
                    releaseInternal()
                }
            }

            _state.update {
                it.copy(
                    modelReady = false,
                    isLoading = false,
                    activeBackend = "NONE",
                    lastError = lastErr?.localizedMessage ?: "Failed to load .litertlm engine",
                    statusMessage = "Engine load failed: ${lastErr?.localizedMessage}"
                )
            }
        }
    }

    suspend fun generateReply(
        systemInstruction: String,
        userPrompt: String
    ): Result<String> = withContext(engineDispatcher) {
        mutex.withLock {
            runCatching {
                val activeEngine = engine ?: error("On-device 2B-3B model is not loaded yet.")
                if (!_state.value.modelReady) error("On-device LLM engine is initializing.")

                val compactSys = systemInstruction.take(1200)
                if (conversation == null || compactSys.hashCode() != activeSystemPromptHash) {
                    runCatching { conversation?.close() }
                    conversation = activeEngine.createConversation(
                        ConversationConfig(
                            systemInstruction = Contents.of(compactSys),
                            samplerConfig = SamplerConfig(topK = 12, topP = 0.92, temperature = 0.6)
                        )
                    )
                    activeSystemPromptHash = compactSys.hashCode()
                }

                val conv = checkNotNull(conversation)
                _state.update { it.copy(isGenerating = true, lastError = null) }
                try {
                    val sb = StringBuilder()
                    conv.sendMessageAsync(userPrompt).collect { message ->
                        sb.append(message.toString())
                    }
                    val out = sb.toString().trim()
                    if (out.isBlank()) error("On-device model generated an empty response.")
                    out
                } finally {
                    _state.update { it.copy(isGenerating = false) }
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                Log.e(TAG, "Local inference failed", err)
                _state.update { it.copy(isGenerating = false, lastError = err.localizedMessage) }
            }
        }
    }

    fun unloadModel(deleteFile: Boolean = false) {
        engineScope.launch {
            mutex.withLock {
                val oldPath = vaultManager.getLocalModelPath()
                releaseInternal()
                if (deleteFile) {
                    if (oldPath.isNotBlank()) runCatching { File(oldPath).delete() }
                    MODEL_CATALOG.forEach { spec ->
                        runCatching { File(modelsDir(), spec.fileName).delete() }
                    }
                    vaultManager.saveLocalModelPath("")
                    refreshStorageAndPartialState()
                    _state.update {
                        it.copy(
                            loadedModelName = "",
                            modelPath = "",
                            statusMessage = "Deleted local model file from device."
                        )
                    }
                } else {
                    _state.update {
                        it.copy(statusMessage = "Unloaded on-device model from RAM.")
                    }
                }
            }
        }
    }

    private suspend fun releaseInternal() {
        _state.update { it.copy(modelReady = false, isLoading = false) }
        while (_state.value.isGenerating) {
            runCatching { conversation?.cancelProcess() }
            delay(80)
        }
        runCatching { conversation?.close() }
        conversation = null
        activeSystemPromptHash = 0
        runCatching { engine?.close() }
        engine = null
        _state.update { it.copy(activeBackend = "NONE") }
    }

    private fun resolveFileName(uri: Uri): String {
        val displayName = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
            }
        }.getOrNull()
        val rawName = (displayName ?: uri.lastPathSegment?.substringAfterLast('/')).orEmpty().trim()
        return if (rawName.endsWith(".litertlm", ignoreCase = true) || rawName.endsWith(".bin", ignoreCase = true)) {
            rawName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        } else {
            val base = rawName.substringBeforeLast('.').ifBlank { "imported_model" }
            "${base.replace(Regex("[^a-zA-Z0-9._-]"), "_")}.litertlm"
        }
    }

    fun release() {
        downloadJob?.cancel()
        engineScope.launch {
            mutex.withLock { releaseInternal() }
            engineExecutor.shutdown()
        }.invokeOnCompletion { engineScope.cancel() }
        ioScope.cancel()
    }
}
