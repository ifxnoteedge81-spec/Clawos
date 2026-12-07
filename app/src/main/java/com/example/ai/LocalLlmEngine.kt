package com.example.ai

import android.content.Context
import android.net.Uri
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
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class LocalLlmModelSpec(
    val id: String,
    val displayName: String,
    val parameterLabel: String,
    val fileName: String,
    val downloadUrl: String,
    val approxSizeLabel: String,
    val minExpectedBytes: Long
)

data class LocalLlmState(
    val modelReady: Boolean = false,
    val isLoading: Boolean = false,
    val isDownloading: Boolean = false,
    val isGenerating: Boolean = false,
    val downloadProgressPercent: Int = 0,
    val downloadedMb: Long = 0L,
    val totalMb: Long = 0L,
    val activeBackend: String = "NONE",
    val loadedModelName: String = "",
    val modelPath: String = "",
    val statusMessage: String = "No 2B-3B on-device model loaded yet.",
    val lastError: String? = null
)

class LocalLlmEngine(
    private val context: Context,
    private val vaultManager: VaultManager
) {
    companion object {
        private const val TAG = "LocalLlmEngine"

        val MODEL_CATALOG: List<LocalLlmModelSpec> = listOf(
            LocalLlmModelSpec(
                id = "gemma-4-e2b",
                displayName = "Gemma 4 E2B (Instruct)",
                parameterLabel = "2.3B Parameters",
                fileName = "gemma-4-E2B-it.litertlm",
                downloadUrl = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm",
                approxSizeLabel = "~2.6 GB",
                minExpectedBytes = 1_500_000_000L
            ),
            LocalLlmModelSpec(
                id = "qwen-3-06b",
                displayName = "Qwen 3 0.6B (Ultra-Fast)",
                parameterLabel = "0.6B Parameters",
                fileName = "Qwen3-0.6B.litertlm",
                downloadUrl = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B.litertlm",
                approxSizeLabel = "~0.6 GB",
                minExpectedBytes = 350_000_000L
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

    private val downloadClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private var engine: Engine? = null
    private var conversation: Conversation? = null
    private var activeSystemPromptHash: Int = 0
    private var downloadJob: Job? = null

    private val _state = MutableStateFlow(LocalLlmState())
    val state: StateFlow<LocalLlmState> = _state.asStateFlow()

    private fun modelsDir(): File = File(context.filesDir, "models").apply { mkdirs() }

    fun getModelCatalog(): List<LocalLlmModelSpec> = MODEL_CATALOG

    fun preloadSavedModelIfPresent() {
        engineScope.launch {
            val savedPath = vaultManager.getLocalModelPath()
            val candidateFile = when {
                savedPath.isNotBlank() && File(savedPath).exists() -> File(savedPath)
                else -> MODEL_CATALOG
                    .map { File(modelsDir(), it.fileName) }
                    .firstOrNull { it.exists() && it.length() >= 25_000_000L }
            }
            if (candidateFile != null && candidateFile.exists() && candidateFile.length() >= 25_000_000L) {
                val label = MODEL_CATALOG.firstOrNull { candidateFile.name == it.fileName }?.displayName
                    ?: candidateFile.nameWithoutExtension
                loadModelInternal(candidateFile.absolutePath, label, preferGpu = true)
            }
        }
    }

    fun loadSavedOrDetectedModel() {
        preloadSavedModelIfPresent()
    }

    fun downloadModel(spec: LocalLlmModelSpec) {
        if (_state.value.isDownloading) return
        downloadJob = ioScope.launch {
            val destFile = File(modelsDir(), spec.fileName)
            val tempFile = File(modelsDir(), "${spec.fileName}.part")
            _state.update {
                it.copy(
                    isDownloading = true,
                    downloadProgressPercent = 0,
                    downloadedMb = 0L,
                    totalMb = 0L,
                    lastError = null,
                    statusMessage = "Downloading ${spec.displayName} (${spec.approxSizeLabel})..."
                )
            }
            try {
                if (destFile.exists() && destFile.length() >= spec.minExpectedBytes) {
                    _state.update {
                        it.copy(
                            isDownloading = false,
                            downloadProgressPercent = 100,
                            statusMessage = "${spec.displayName} already downloaded. Initializing..."
                        )
                    }
                    vaultManager.saveLocalModelPath(destFile.absolutePath)
                    vaultManager.saveLocalModelId(spec.id)
                    engineScope.launch {
                        loadModelInternal(destFile.absolutePath, spec.displayName, preferGpu = true)
                    }
                    return@launch
                }

                val req = Request.Builder()
                    .url(spec.downloadUrl)
                    .header("User-Agent", "ClawOS-Android/1.0")
                    .build()

                downloadClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        error("HTTP ${resp.code} while downloading ${spec.fileName}")
                    }
                    val body = resp.body ?: error("Empty download response body.")
                    val totalBytes = body.contentLength()
                    val totalMb = if (totalBytes > 0) totalBytes / (1024L * 1024L) else 0L
                    var downloaded = 0L

                    body.byteStream().use { input ->
                        FileOutputStream(tempFile).use { output ->
                            val buf = ByteArray(64 * 1024)
                            var lastUiUpdateMs = 0L
                            while (true) {
                                val read = input.read(buf)
                                if (read < 0) break
                                output.write(buf, 0, read)
                                downloaded += read
                                val now = System.currentTimeMillis()
                                if (now - lastUiUpdateMs > 250L) {
                                    lastUiUpdateMs = now
                                    val pct = if (totalBytes > 0) {
                                        ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
                                    } else 0
                                    _state.update {
                                        it.copy(
                                            downloadProgressPercent = pct,
                                            downloadedMb = downloaded / (1024L * 1024L),
                                            totalMb = totalMb,
                                            statusMessage = "Downloading ${spec.displayName}: ${downloaded / (1024L * 1024L)} MB" +
                                                if (totalMb > 0) " / $totalMb MB ($pct%)" else ""
                                        )
                                    }
                                }
                            }
                            output.flush()
                        }
                    }
                }

                val finalSize = tempFile.length()
                require(finalSize >= 50_000_000L && (spec.minExpectedBytes <= 0L || finalSize >= spec.minExpectedBytes / 2L)) {
                    "Downloaded file is incomplete (${finalSize / (1024 * 1024)} MB). Check storage/network and retry."
                }
                if (destFile.exists()) destFile.delete()
                check(tempFile.renameTo(destFile)) { "Failed to finalize model file." }

                vaultManager.saveLocalModelPath(destFile.absolutePath)
                vaultManager.saveLocalModelId(spec.id)
                _state.update {
                    it.copy(
                        isDownloading = false,
                        downloadProgressPercent = 100,
                        downloadedMb = finalSize / (1024L * 1024L),
                        totalMb = finalSize / (1024L * 1024L),
                        statusMessage = "Downloaded ${spec.displayName}. Loading into neural engine..."
                    )
                }
                engineScope.launch {
                    loadModelInternal(destFile.absolutePath, spec.displayName, preferGpu = true)
                }
            } catch (e: CancellationException) {
                tempFile.delete()
                _state.update {
                    it.copy(
                        isDownloading = false,
                        statusMessage = "Model download cancelled."
                    )
                }
                throw e
            } catch (e: Exception) {
                tempFile.delete()
                Log.e(TAG, "Model download failed", e)
                _state.update {
                    it.copy(
                        isDownloading = false,
                        lastError = e.localizedMessage ?: "Download failed",
                        statusMessage = "Download failed: ${e.localizedMessage}"
                    )
                }
            }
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
                        val buf = ByteArray(64 * 1024)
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
                    "File too small (${tempFile.length() / 1024} KB). Select a real .litertlm 1B-3B model file."
                }
                if (destFile.exists()) destFile.delete()
                check(tempFile.renameTo(destFile)) { "Could not store imported model." }

                vaultManager.saveLocalModelPath(destFile.absolutePath)
                vaultManager.saveLocalModelId(fileName)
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
        val name = uri.lastPathSegment?.substringAfterLast('/')?.trim().orEmpty()
        return if (name.endsWith(".litertlm", ignoreCase = true) || name.endsWith(".bin", ignoreCase = true)) {
            name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        } else {
            "imported_model.litertlm"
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
