package com.example.vision

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Base64
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.transformer.Composition
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import com.example.ai.AIRouterManager
import com.example.core.VaultManager
import com.example.memory.MemoryManager
import com.example.sensors.SensorHealthManager
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.coroutines.resume
import kotlin.math.hypot
import kotlin.math.sqrt

data class CameraVisionState(
    val cameraReady: Boolean = false,
    val ownerFaceEnrolled: Boolean = false,
    val lastFaceVerified: Boolean? = null,
    val lastFaceSimilarity: Float = 0f,
    val selfieCountdown: Int? = null,
    val isProcessingMedia: Boolean = false,
    val lastCapturePath: String = "",
    val lastVideoAnalysis: String = "",
    val lastStatus: String = "Camera & Media3 Ready"
)

class CameraVisionManager(
    private val context: Context,
    private val vaultManager: VaultManager,
    private val memoryManager: MemoryManager,
    private val sensorHealthManager: SensorHealthManager,
    private val aiRouterManager: AIRouterManager
) {

    companion object {
        private const val FACE_MATCH_THRESHOLD = 0.88f
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var imageCapture: ImageCapture? = null
    private var cameraProvider: ProcessCameraProvider? = null

    private val faceDetector by lazy {
        val opts = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
            .build()
        FaceDetection.getClient(opts)
    }

    private val _state = MutableStateFlow(
        CameraVisionState(ownerFaceEnrolled = vaultManager.getFaceEmbeddingJson().isNotBlank())
    )
    val state: StateFlow<CameraVisionState> = _state.asStateFlow()

    fun bindCamera(
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
        useFrontCamera: Boolean = true
    ) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            _state.value = _state.value.copy(lastStatus = "Camera permission required.")
            return
        }
        if (sensorHealthManager.health.value.pauseHeavyMediaTasks) {
            _state.value = _state.value.copy(
                cameraReady = false,
                lastStatus = "Battery <15% (not charging): CameraX paused to save power."
            )
            return
        }

        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            runCatching {
                val provider = future.get()
                cameraProvider = provider
                val preview = Preview.Builder().build().also {
                    it.surfaceProvider = previewView.surfaceProvider
                }
                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                imageCapture = capture
                val selector = if (useFrontCamera) {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                } else {
                    CameraSelector.DEFAULT_BACK_CAMERA
                }
                provider.unbindAll()
                provider.bindToLifecycle(lifecycleOwner, selector, preview, capture)
                _state.value = _state.value.copy(
                    cameraReady = true,
                    lastStatus = if (useFrontCamera) "Front CameraX active" else "Rear CameraX active"
                )
            }.onFailure { err ->
                _state.value = _state.value.copy(
                    cameraReady = false,
                    lastStatus = "Camera bind error: ${err.message}"
                )
            }
        }, ContextCompat.getMainExecutor(context))
    }

    fun unbindCamera() {
        cameraProvider?.unbindAll()
        _state.value = _state.value.copy(cameraReady = false)
    }

    fun enrollOwnerFace() {
        val capture = imageCapture ?: run {
            _state.value = _state.value.copy(lastStatus = "Open CameraX preview first to enroll face.")
            return
        }
        scope.launch {
            _state.value = _state.value.copy(lastStatus = "Scanning owner face geometry via ML Kit...")
            val proxy = captureFrameInMemory(capture) ?: run {
                _state.value = _state.value.copy(lastStatus = "Failed to capture frame.")
                return@launch
            }
            val embedding = extractFaceEmbeddingFromProxy(proxy)
            proxy.close()
            if (embedding == null) {
                _state.value = _state.value.copy(lastStatus = "No clear face with landmarks detected. Look at camera.")
                return@launch
            }
            val arr = JSONArray().apply { embedding.forEach { put(it.toDouble()) } }
            vaultManager.saveFaceEmbeddingJson(arr.toString())
            _state.value = _state.value.copy(
                ownerFaceEnrolled = true,
                lastStatus = "Owner face embedding enrolled securely."
            )
            memoryManager.logActivity("CameraVision", "EnrollFace", "Saved owner facial embedding")
        }
    }

    fun verifyOwnerFace(onVerified: (() -> Unit)? = null) {
        val enrolledRaw = vaultManager.getFaceEmbeddingJson()
        if (enrolledRaw.isBlank()) {
            _state.value = _state.value.copy(lastStatus = "Enroll owner face first.")
            return
        }
        val capture = imageCapture ?: run {
            _state.value = _state.value.copy(lastStatus = "Open CameraX preview first.")
            return
        }
        scope.launch {
            val proxy = captureFrameInMemory(capture) ?: return@launch
            val sample = extractFaceEmbeddingFromProxy(proxy)
            proxy.close()
            if (sample == null) {
                _state.value = _state.value.copy(
                    lastFaceVerified = false,
                    lastStatus = "No face visible for verification."
                )
                return@launch
            }
            val enrolled = parseFloatArray(enrolledRaw)
            val sim = cosineSimilarity(enrolled, sample)
            val ok = sim >= FACE_MATCH_THRESHOLD
            _state.value = _state.value.copy(
                lastFaceVerified = ok,
                lastFaceSimilarity = sim,
                lastStatus = if (ok) "Owner face verified (${(sim * 100).toInt()}%)!" else "Face mismatch (${(sim * 100).toInt()}%)."
            )
            if (ok) onVerified?.invoke()
        }
    }

    fun takeHandsFreeSelfieWithCountdown() {
        if (sensorHealthManager.health.value.pauseHeavyMediaTasks) {
            _state.value = _state.value.copy(lastStatus = "Paused: Battery <15% and not charging.")
            return
        }
        val capture = imageCapture ?: run {
            _state.value = _state.value.copy(lastStatus = "Bind CameraX preview first.")
            return
        }
        scope.launch {
            for (sec in 3 downTo 1) {
                _state.value = _state.value.copy(
                    selfieCountdown = sec,
                    lastStatus = "Face countdown: $sec..."
                )
                delay(900L)
            }
            _state.value = _state.value.copy(selfieCountdown = null)
            val outDir = File(context.filesDir, "captures").apply { mkdirs() }
            val outFile = File(outDir, "clawos_capture_${System.currentTimeMillis()}.jpg")
            val opts = ImageCapture.OutputFileOptions.Builder(outFile).build()
            capture.takePicture(
                opts,
                ContextCompat.getMainExecutor(context),
                object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                        _state.value = _state.value.copy(
                            lastCapturePath = outFile.absolutePath,
                            lastStatus = "Photo saved: ${outFile.name}"
                        )
                    }

                    override fun onError(exception: ImageCaptureException) {
                        _state.value = _state.value.copy(lastStatus = "Capture failed: ${exception.message}")
                    }
                }
            )
        }
    }

    /**
     * Direct .mp4 frame extraction via MediaMetadataRetriever -> AI Vision title/description/hashtags.
     * Enforces Battery <15% guard automatically.
     */
    fun analyzeVideoForSocialMetadata(videoUri: Uri) {
        if (sensorHealthManager.health.value.pauseHeavyMediaTasks) {
            _state.value = _state.value.copy(
                lastStatus = "Heavy video analysis paused: Battery below 15% and not charging."
            )
            return
        }
        scope.launch {
            _state.value = _state.value.copy(
                isProcessingMedia = true,
                lastStatus = "Extracting key frame from .mp4 via MediaMetadataRetriever..."
            )
            val b64Frame = withContext(Dispatchers.IO) {
                runCatching {
                    val retriever = MediaMetadataRetriever()
                    retriever.setDataSource(context, videoUri)
                    val frame = retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: retriever.frameAtTime
                    retriever.release()
                    if (frame != null) {
                        val scaled = Bitmap.createScaledBitmap(frame, 640, (frame.height * 640 / frame.width.coerceAtLeast(1)).coerceAtLeast(360), true)
                        val baos = ByteArrayOutputStream()
                        scaled.compress(Bitmap.CompressFormat.JPEG, 75, baos)
                        if (scaled != frame) scaled.recycle()
                        frame.recycle()
                        Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                    } else null
                }.getOrNull()
            }

            if (b64Frame == null) {
                _state.value = _state.value.copy(
                    isProcessingMedia = false,
                    lastStatus = "Could not extract video frame from selected .mp4."
                )
                return@launch
            }

            val prompt = "Analyze this video keyframe and generate: 1) Catchy short Title, 2) Bilingual/Banglish-friendly Description, 3) 8 high-reach TikTok/Facebook/Reels Hashtags."
            val res = aiRouterManager.analyzeVisionBase64(prompt, b64Frame, "image/jpeg")
            res.onSuccess { text ->
                _state.value = _state.value.copy(
                    isProcessingMedia = false,
                    lastVideoAnalysis = text,
                    lastStatus = "Generated social title & hashtags from .mp4!"
                )
            }.onFailure { err ->
                _state.value = _state.value.copy(
                    isProcessingMedia = false,
                    lastStatus = "Video AI analysis failed: ${err.message}"
                )
            }
        }
    }

    /**
     * Lightweight background Media3 Transformer clip re-encode/trim (first 15 seconds).
     */
    fun trimClipWithMedia3(videoUri: Uri) {
        if (sensorHealthManager.health.value.pauseHeavyMediaTasks) {
            _state.value = _state.value.copy(
                lastStatus = "Media3 Transformer paused: Battery <15% and not charging."
            )
            return
        }
        val outDir = File(context.filesDir, "media3_exports").apply { mkdirs() }
        val outFile = File(outDir, "clawos_clip_${System.currentTimeMillis()}.mp4")
        val mediaItem = MediaItem.Builder()
            .setUri(videoUri)
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(0L)
                    .setEndPositionMs(15_000L)
                    .build()
            )
            .build()

        _state.value = _state.value.copy(
            isProcessingMedia = true,
            lastStatus = "Media3 Transformer encoding 15s clip..."
        )

        val transformer = Transformer.Builder(context)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    _state.value = _state.value.copy(
                        isProcessingMedia = false,
                        lastCapturePath = outFile.absolutePath,
                        lastStatus = "Media3 export complete: ${outFile.name}"
                    )
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    _state.value = _state.value.copy(
                        isProcessingMedia = false,
                        lastStatus = "Media3 error: ${exportException.message}"
                    )
                }
            })
            .build()

        transformer.start(mediaItem, outFile.absolutePath)
    }

    private suspend fun captureFrameInMemory(capture: ImageCapture): ImageProxy? =
        suspendCancellableCoroutine { cont ->
            capture.takePicture(
                ContextCompat.getMainExecutor(context),
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        if (cont.isActive) cont.resume(image) else image.close()
                    }

                    override fun onError(exception: ImageCaptureException) {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            )
        }

    @androidx.annotation.OptIn(androidx.camera.core.ExperimentalGetImage::class)
    private suspend fun extractFaceEmbeddingFromProxy(proxy: ImageProxy): FloatArray? {
        val mediaImage = proxy.image ?: return null
        val input = InputImage.fromMediaImage(mediaImage, proxy.imageInfo.rotationDegrees)
        val faces = suspendCancellableCoroutine<List<Face>> { cont ->
            faceDetector.process(input)
                .addOnSuccessListener { list -> if (cont.isActive) cont.resume(list) }
                .addOnFailureListener { if (cont.isActive) cont.resume(emptyList()) }
        }
        val face = faces.firstOrNull() ?: return null
        return computeNormalizedFacialGeometry(face)
    }

    private fun computeNormalizedFacialGeometry(face: Face): FloatArray? {
        val leftEye = face.getLandmark(FaceLandmark.LEFT_EYE)?.position ?: return null
        val rightEye = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position ?: return null
        val nose = face.getLandmark(FaceLandmark.NOSE_BASE)?.position ?: return null
        val mouthLeft = face.getLandmark(FaceLandmark.MOUTH_LEFT)?.position ?: return null
        val mouthRight = face.getLandmark(FaceLandmark.MOUTH_RIGHT)?.position ?: return null

        val eyeDist = hypot((rightEye.x - leftEye.x).toDouble(), (rightEye.y - leftEye.y).toDouble())
            .toFloat().coerceAtLeast(1f)
        val midEyeX = (leftEye.x + rightEye.x) / 2f
        val midEyeY = (leftEye.y + rightEye.y) / 2f

        val raw = floatArrayOf(
            hypot((nose.x - midEyeX).toDouble(), (nose.y - midEyeY).toDouble()).toFloat() / eyeDist,
            hypot((mouthLeft.x - leftEye.x).toDouble(), (mouthLeft.y - leftEye.y).toDouble()).toFloat() / eyeDist,
            hypot((mouthRight.x - rightEye.x).toDouble(), (mouthRight.y - rightEye.y).toDouble()).toFloat() / eyeDist,
            hypot((mouthRight.x - mouthLeft.x).toDouble(), (mouthRight.y - mouthLeft.y).toDouble()).toFloat() / eyeDist,
            hypot((nose.x - mouthLeft.x).toDouble(), (nose.y - mouthLeft.y).toDouble()).toFloat() / eyeDist,
            hypot((nose.x - mouthRight.x).toDouble(), (nose.y - mouthRight.y).toDouble()).toFloat() / eyeDist
        )
        var norm = 0f
        raw.forEach { norm += it * it }
        val denom = sqrt(norm).coerceAtLeast(1e-6f)
        return FloatArray(raw.size) { i -> raw[i] / denom }
    }

    private fun parseFloatArray(raw: String): FloatArray {
        val arr = JSONArray(raw)
        return FloatArray(arr.length()) { i -> arr.getDouble(i).toFloat() }
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0f
        var na = 0f
        var nb = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        val d = sqrt(na) * sqrt(nb)
        return if (d > 1e-6f) (dot / d).coerceIn(-1f, 1f) else 0f
    }
}
