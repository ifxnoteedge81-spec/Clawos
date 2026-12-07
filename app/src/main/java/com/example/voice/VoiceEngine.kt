package com.example.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.example.ai.AIRouterManager
import com.example.core.VaultManager
import com.example.memory.MemoryManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

data class VoiceprintPartSummary(
    val id: String,
    val label: String,
    val durationSec: Int,
    val segmentCount: Int,
    val createdAt: Long
)

private data class VoiceprintPart(
    val id: String,
    val label: String,
    val durationSec: Int,
    val vectors: List<FloatArray>,
    val createdAt: Long
)

data class VoiceEngineState(
    val isRecordingVoiceprint: Boolean = false,
    val isBatchImporting: Boolean = false,
    val importProgressLabel: String = "",
    val isListeningSpeech: Boolean = false,
    val isSpeaking: Boolean = false,
    val bluetoothScoConnected: Boolean = false,
    val handsFreeWakeEnabled: Boolean = true,
    val silentAlwaysOn: Boolean = true,
    val continuousConversationEnabled: Boolean = true,
    val isWakeMonitorActive: Boolean = false,
    val isConversationActive: Boolean = false,
    val hardwareNsAvailable: Boolean = false,
    val hardwareAecAvailable: Boolean = false,
    val micYieldedForCall: Boolean = false,
    val micYieldedForExternalApp: Boolean = false,
    val voiceLockEnabled: Boolean = true,
    val enrolledSamplesCount: Int = 0,
    val voiceprintParts: List<VoiceprintPartSummary> = emptyList(),
    val lastMatchConfidence: Float = 0f,
    val lastVoiceLockPassed: Boolean? = null,
    val lastTranscript: String = "",
    val lastStatus: String = "Voice Engine Ready",
    val geminiLiveConnected: Boolean = false
)

class VoiceEngine(
    private val context: Context,
    private val vaultManager: VaultManager,
    private val memoryManager: MemoryManager,
    private val aiRouterManager: AIRouterManager
) : TextToSpeech.OnInitListener {

    companion object {
        private const val SAMPLE_RATE = 16_000
        private const val MFCC_COEFFS = 13
        private const val VOICE_MATCH_THRESHOLD = 0.75f
        private const val VOICEPRINT_SCHEMA_V2 = 2
        private const val WAKE_RING_SAMPLES = 24_000 // 1.5s @ 16kHz
        private const val MAX_TOTAL_VOICEPRINT_VECTORS = 300
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val telephonyManager = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager

    private val _state = MutableStateFlow(VoiceEngineState())
    val state: StateFlow<VoiceEngineState> = _state.asStateFlow()

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var speechRecognizer: SpeechRecognizer? = null
    private var activeVoiceJob: Job? = null
    private var wakeMonitorJob: Job? = null
    private var pendingAutoListenAfterSpeak = false
    private var geminiLiveSocket: WebSocket? = null
    private val okHttp = OkHttpClient()
    private var consecutiveFollowUpMisses = 0

    private val ownAudioSessionIds = Collections.synchronizedSet(mutableSetOf<Int>())
    @Volatile private var isClawSpeechRecognizerActive = false
    @Volatile private var isExternalWebViewMicActive = false
    private var externalResumeJob: Job? = null
    private var externalPollJob: Job? = null

    private var onRecognizedCommandCallback: ((String, Boolean) -> Unit)? = null
    private var telephonyCallback: Any? = null
    @Suppress("DEPRECATION")
    private var legacyPhoneListener: PhoneStateListener? = null
    private var audioFocusRequest: AudioFocusRequest? = null

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshBluetoothAudioState()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refreshBluetoothAudioState()
            if (!_state.value.bluetoothScoConnected) {
                disableBluetoothScoRouting()
                _state.value = _state.value.copy(
                    lastStatus = "Bluetooth disconnected — Phone Mic & Speaker active."
                )
                ensureWakeMonitorIfReady()
            }
        }
    }

    private val audioRecordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
            handleRecordingConfigs(configs.orEmpty())
        }
    }

    init {
        if (vaultManager.getVoiceprintSchemaVersion() < VOICEPRINT_SCHEMA_V2) {
            vaultManager.saveVoiceprintsJson("[]")
            vaultManager.saveVoiceprintPartsJson("[]")
            vaultManager.setVoiceprintSchemaVersion(VOICEPRINT_SCHEMA_V2)
        }
        migrateLegacyVoiceprintsIfNeeded()
        _state.value = _state.value.copy(
            handsFreeWakeEnabled = vaultManager.isHandsFreeWakeEnabled(),
            silentAlwaysOn = vaultManager.isSilentWakeEnabled(),
            voiceLockEnabled = vaultManager.isVoiceLockEnabled(),
            continuousConversationEnabled = vaultManager.isContinuousVoiceChatEnabled()
        )
        tts = TextToSpeech(context.applicationContext, this)
        refreshEnrolledCount()
        refreshBluetoothAudioState()
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
        audioManager.registerAudioRecordingCallback(audioRecordingCallback, mainHandler)
        registerCallYieldMonitor()
        runCatching { handleRecordingConfigs(audioManager.activeRecordingConfigurations) }
        ensureWakeMonitorIfReady()
    }

    override fun onInit(status: Int) {
        ttsReady = status == TextToSpeech.SUCCESS
        if (ttsReady) {
            tts?.language = Locale.forLanguageTag("bn-BD")
            tts?.setSpeechRate(1.12f)
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    mainHandler.post {
                        _state.value = _state.value.copy(isSpeaking = true)
                    }
                }

                override fun onDone(utteranceId: String?) {
                    mainHandler.post {
                        _state.value = _state.value.copy(isSpeaking = false)
                        abandonAudioFocus()
                        if (pendingAutoListenAfterSpeak) {
                            pendingAutoListenAfterSpeak = false
                            mainHandler.postDelayed({
                                startHandsFreeListening(
                                    languageTag = "bn-BD",
                                    fromWakeMonitor = true,
                                    skipWakeWordCheck = true,
                                    fromConversationLoop = true
                                )
                            }, 140L)
                        } else {
                            mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, 250L)
                        }
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    mainHandler.post {
                        pendingAutoListenAfterSpeak = false
                        _state.value = _state.value.copy(isSpeaking = false)
                        abandonAudioFocus()
                        mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, 450L)
                    }
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    mainHandler.post {
                        pendingAutoListenAfterSpeak = false
                        _state.value = _state.value.copy(isSpeaking = false)
                        abandonAudioFocus()
                        mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, 450L)
                    }
                }
            })
        }
    }

    fun setOnRecognizedCommandListener(listener: (spokenText: String, isContinuousVoiceSession: Boolean) -> Unit) {
        onRecognizedCommandCallback = listener
    }

    fun setVoiceLockEnabled(enabled: Boolean) {
        vaultManager.setVoiceLockEnabled(enabled)
        _state.value = _state.value.copy(
            voiceLockEnabled = enabled,
            lastStatus = if (enabled) "Owner Voice Lock ON (only your voice unlocks mic)" else "Owner Voice Lock OFF"
        )
    }

    fun setContinuousConversationEnabled(enabled: Boolean) {
        vaultManager.setContinuousVoiceChatEnabled(enabled)
        _state.value = _state.value.copy(
            continuousConversationEnabled = enabled,
            isConversationActive = if (!enabled) false else _state.value.isConversationActive
        )
    }

    fun setHandsFreeWakeEnabled(enabled: Boolean) {
        vaultManager.setHandsFreeWakeEnabled(enabled)
        _state.value = _state.value.copy(handsFreeWakeEnabled = enabled)
        if (enabled) {
            ensureWakeMonitorIfReady()
        } else {
            stopWakeWordMonitor()
            _state.value = _state.value.copy(
                isConversationActive = false,
                lastStatus = "Hands-free Phone Mic wake paused."
            )
        }
    }

    fun setSilentAlwaysOn(enabled: Boolean) {
        vaultManager.setSilentWakeEnabled(enabled)
        _state.value = _state.value.copy(
            silentAlwaysOn = enabled,
            lastStatus = if (enabled) "Silent Always-On active (zero beeps, no audio silencing)." else "Standard audio focus mode."
        )
    }

    fun setExternalWebViewMicActive(active: Boolean) {
        isExternalWebViewMicActive = active
        mainHandler.post {
            if (active) {
                onExternalMicActivated()
            } else {
                val activeConfigs = runCatching { audioManager.activeRecordingConfigurations }.getOrElse { emptyList() }
                handleRecordingConfigs(activeConfigs)
            }
        }
    }

    fun onForegroundAppChanged(packageName: String) {
        if (!_state.value.micYieldedForExternalApp) return
        mainHandler.post {
            val activeConfigs = runCatching { audioManager.activeRecordingConfigurations }.getOrElse { emptyList() }
            handleRecordingConfigs(activeConfigs)
        }
    }

    private fun isExternalMicInConfigs(configs: List<AudioRecordingConfiguration>): Boolean {
        if (isExternalWebViewMicActive) return true
        val externalCount = configs.count { it.clientAudioSessionId !in ownAudioSessionIds }
        return if (isClawSpeechRecognizerActive) {
            externalCount >= 2
        } else {
            externalCount >= 1
        }
    }

    private fun handleRecordingConfigs(configs: List<AudioRecordingConfiguration>) {
        if (isExternalMicInConfigs(configs)) {
            onExternalMicActivated()
        } else if (_state.value.micYieldedForExternalApp) {
            scheduleExternalMicResume()
        }
    }

    private fun onExternalMicActivated() {
        externalResumeJob?.cancel()
        val wasYielded = _state.value.micYieldedForExternalApp
        stopWakeWordMonitor()
        isClawSpeechRecognizerActive = false
        pendingAutoListenAfterSpeak = false
        activeVoiceJob?.cancel()
        runCatching {
            speechRecognizer?.stopListening()
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
            speechRecognizer = null
        }
        runCatching { tts?.stop() }
        abandonAudioFocus()

        _state.value = _state.value.copy(
            micYieldedForExternalApp = true,
            isListeningSpeech = false,
            isSpeaking = false,
            isConversationActive = false,
            lastStatus = if (!wasYielded) {
                "Paused silently: external app/website is using mic."
            } else {
                _state.value.lastStatus
            }
        )

        if (externalPollJob?.isActive != true) {
            externalPollJob = scope.launch {
                while (isActive && _state.value.micYieldedForExternalApp) {
                    delay(650L)
                    val configs = runCatching { audioManager.activeRecordingConfigurations }.getOrElse { emptyList() }
                    if (!isExternalMicInConfigs(configs)) {
                        scheduleExternalMicResume()
                        break
                    }
                }
            }
        }
    }

    private fun scheduleExternalMicResume() {
        if (externalResumeJob?.isActive == true) return
        externalResumeJob = scope.launch {
            delay(550L)
            val configs = runCatching { audioManager.activeRecordingConfigurations }.getOrElse { emptyList() }
            if (!isExternalMicInConfigs(configs) && _state.value.micYieldedForExternalApp) {
                externalPollJob?.cancel()
                _state.value = _state.value.copy(
                    micYieldedForExternalApp = false,
                    lastStatus = "External app/website finished — Silent Always-On resumed."
                )
                ensureWakeMonitorIfReady()
            }
        }
    }

    fun ensureWakeMonitorIfReady() {
        if (!_state.value.handsFreeWakeEnabled) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        if (_state.value.micYieldedForCall || _state.value.micYieldedForExternalApp || isExternalWebViewMicActive ||
            _state.value.isRecordingVoiceprint || _state.value.isBatchImporting ||
            _state.value.isListeningSpeech || _state.value.isSpeaking) return
        if (wakeMonitorJob?.isActive == true) return
        startWakeWordMonitor()
    }

    fun stopWakeWordMonitor() {
        wakeMonitorJob?.cancel()
        wakeMonitorJob = null
        _state.value = _state.value.copy(isWakeMonitorActive = false)
    }

    private fun startWakeWordMonitor() {
        wakeMonitorJob?.cancel()
        wakeMonitorJob = scope.launch(Dispatchers.IO) {
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)

            val recorder = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
            }.getOrNull() ?: return@launch

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { recorder.release() }
                return@launch
            }

            val sessionId = recorder.audioSessionId
            ownAudioSessionIds.add(sessionId)

            var ns: NoiseSuppressor? = null
            var aec: AcousticEchoCanceler? = null
            var triggeredWakeSpeech = false
            var ownerLockedOut = false
            var preemptedByExternal = false

            try {
                if (NoiseSuppressor.isAvailable()) {
                    ns = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
                }
                if (AcousticEchoCanceler.isAvailable()) {
                    aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
                }
                recorder.startRecording()

                val nsAvail = ns != null
                val aecAvail = aec != null
                val partsNow = loadVoiceprintParts()
                val enrolledNow = partsNow.flatMap { it.vectors }
                val lockActive = _state.value.voiceLockEnabled && enrolledNow.isNotEmpty()
                mainHandler.post {
                    val modeLabel = if (_state.value.bluetoothScoConnected) "BT" else "Phone Mic"
                    val encLabel = if (nsAvail || aecAvail) "HW+DSP ENC" else "DSP ENC"
                    val lockText = if (lockActive) "Owner Locked (${partsNow.size} parts)" else "Enroll Voice to Lock"
                    _state.value = _state.value.copy(
                        isWakeMonitorActive = true,
                        hardwareNsAvailable = nsAvail,
                        hardwareAecAvailable = aecAvail,
                        lastStatus = "Silent Standby ($modeLabel • $encLabel • $lockText)"
                    )
                }

                val chunk = ShortArray(640) // 40ms @ 16kHz for rapid millisecond wake response
                val ring = ShortArray(WAKE_RING_SAMPLES)
                var ringWritePos = 0
                var ringFilled = 0

                var noiseFloor = 0.011f
                var speechFrames = 0
                var postTriggerCaptureChunks = 0
                var capturingForSpeakerCheck = false
                var consecutiveReadErrors = 0

                while (isActive) {
                    val read = recorder.read(chunk, 0, chunk.size)
                    if (read < 0) {
                        consecutiveReadErrors++
                        if (consecutiveReadErrors >= 3) {
                            preemptedByExternal = true
                            break
                        }
                        delay(20)
                        continue
                    }
                    if (read == 0) {
                        delay(15)
                        continue
                    }
                    consecutiveReadErrors = 0

                    for (i in 0 until read) {
                        ring[ringWritePos] = chunk[i]
                        ringWritePos = (ringWritePos + 1) % WAKE_RING_SAMPLES
                        if (ringFilled < WAKE_RING_SAMPLES) ringFilled++
                    }

                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val s = chunk[i] / 32768f
                        sumSq += s * s
                    }
                    val rms = sqrt(sumSq / read).toFloat()
                    noiseFloor = (0.96f * noiseFloor + 0.04f * minOf(rms, noiseFloor * 1.75f + 0.006f))
                        .coerceIn(0.004f, 0.055f)
                    val threshold = maxOf(0.028f, noiseFloor * 3.0f)

                    if (!capturingForSpeakerCheck) {
                        if (rms >= threshold) {
                            speechFrames++
                            if (speechFrames >= 2) { // ~80ms fast speech onset
                                val enrolled = loadVoiceprints()
                                if (!_state.value.voiceLockEnabled || enrolled.isEmpty()) {
                                    triggeredWakeSpeech = true
                                    break
                                } else {
                                    capturingForSpeakerCheck = true
                                    postTriggerCaptureChunks = 0
                                }
                            }
                        } else {
                            speechFrames = (speechFrames - 1).coerceAtLeast(0)
                        }
                    } else {
                        postTriggerCaptureChunks++
                        if (postTriggerCaptureChunks >= 5 || (rms < threshold * 0.65f && postTriggerCaptureChunks >= 3)) {
                            val enrolled = loadVoiceprints()
                            if (!_state.value.voiceLockEnabled || enrolled.isEmpty()) {
                                triggeredWakeSpeech = true
                                break
                            }
                            val sampleLen = ringFilled.coerceAtMost(WAKE_RING_SAMPLES)
                            val phrasePcm = ShortArray(sampleLen)
                            val startIdx = (ringWritePos - sampleLen + WAKE_RING_SAMPLES) % WAKE_RING_SAMPLES
                            for (i in 0 until sampleLen) {
                                phrasePcm[i] = ring[(startIdx + i) % WAKE_RING_SAMPLES]
                            }

                            val cleaned = applySpectralNoiseGate(phrasePcm)
                            val (sampleMfcc, voicedFrames) = computeMfccWithFrameCount(cleaned)
                            val bestSim = if (voicedFrames >= 5) {
                                enrolled.maxOf { cosineSimilarity(it, sampleMfcc) }
                            } else {
                                0f
                            }

                            if (bestSim >= VOICE_MATCH_THRESHOLD) {
                                triggeredWakeSpeech = true
                                mainHandler.post {
                                    _state.value = _state.value.copy(
                                        lastMatchConfidence = bestSim,
                                        lastVoiceLockPassed = true
                                    )
                                }
                                break
                            } else {
                                // Non-owner speaker rejected BEFORE turning on SpeechRecognizer!
                                ownerLockedOut = true
                                capturingForSpeakerCheck = false
                                speechFrames = 0
                                ringFilled = 0
                                ringWritePos = 0
                                mainHandler.post {
                                    _state.value = _state.value.copy(
                                        lastMatchConfidence = bestSim,
                                        lastVoiceLockPassed = false,
                                        lastStatus = "Voice Lock blocked other voice (${(bestSim * 100).toInt()}% < ${(VOICE_MATCH_THRESHOLD * 100).toInt()}%)"
                                    )
                                }
                                delay(450L)
                            }
                        }
                    }
                }
            } catch (_: CancellationException) {
                triggeredWakeSpeech = false
            } catch (_: Exception) {
                triggeredWakeSpeech = false
            } finally {
                runCatching { recorder.stop() }
                runCatching { ns?.release() }
                runCatching { aec?.release() }
                runCatching { recorder.release() }
                ownAudioSessionIds.remove(sessionId)
                mainHandler.post {
                    _state.value = _state.value.copy(isWakeMonitorActive = false)
                    val canTrigger = triggeredWakeSpeech &&
                        _state.value.handsFreeWakeEnabled &&
                        !_state.value.micYieldedForCall &&
                        !_state.value.micYieldedForExternalApp &&
                        !isExternalWebViewMicActive
                    if (canTrigger) {
                        consecutiveFollowUpMisses = 0
                        startHandsFreeListening(
                            languageTag = "bn-BD",
                            fromWakeMonitor = true,
                            skipWakeWordCheck = false,
                            fromConversationLoop = false
                        )
                    } else if (preemptedByExternal) {
                        val activeConfigs = runCatching { audioManager.activeRecordingConfigurations }.getOrElse { emptyList() }
                        if (isExternalMicInConfigs(activeConfigs)) {
                            onExternalMicActivated()
                        } else {
                            mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, 700L)
                        }
                    } else if (ownerLockedOut) {
                        mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, 350L)
                    }
                }
            }
        }
    }

    fun refreshEnrolledCount() {
        val parts = loadVoiceprintParts()
        val count = parts.sumOf { it.vectors.size }
        val summaries = parts.map {
            VoiceprintPartSummary(
                id = it.id,
                label = it.label,
                durationSec = it.durationSec,
                segmentCount = it.vectors.size,
                createdAt = it.createdAt
            )
        }
        _state.value = _state.value.copy(
            enrolledSamplesCount = count,
            voiceprintParts = summaries
        )
    }

    fun clearVoiceprints() {
        vaultManager.saveVoiceprintsJson("[]")
        vaultManager.saveVoiceprintPartsJson("[]")
        _state.value = _state.value.copy(
            enrolledSamplesCount = 0,
            voiceprintParts = emptyList(),
            lastMatchConfidence = 0f,
            lastVoiceLockPassed = null,
            lastStatus = "Cleared all enrolled owner voiceprint parts."
        )
        ensureWakeMonitorIfReady()
    }

    fun removeVoiceprintPart(partId: String) {
        val updated = loadVoiceprintParts().filterNot { it.id == partId }
        saveVoiceprintParts(updated)
        refreshEnrolledCount()
        _state.value = _state.value.copy(
            lastStatus = "Removed voice part (${updated.size} parts / ${_state.value.enrolledSamplesCount} segments remaining)."
        )
        ensureWakeMonitorIfReady()
    }

    fun refreshBluetoothAudioState() {
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val hasBt = devices.any {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
        }
        _state.value = _state.value.copy(bluetoothScoConnected = hasBt)
    }

    private fun enableBluetoothScoRouting() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val btComm = audioManager.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                if (btComm != null) {
                    audioManager.setCommunicationDevice(btComm)
                }
            } else {
                @Suppress("DEPRECATION")
                audioManager.startBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = true
            }
        }
    }

    private fun disableBluetoothScoRouting() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = false
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
            }
        }
    }

    private fun registerCallYieldMonitor() {
        val hasPhoneState = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        val tm = telephonyManager ?: return
        if (!hasPhoneState) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    handleCallState(state)
                }
            }
            telephonyCallback = cb
            runCatching { tm.registerTelephonyCallback(context.mainExecutor, cb) }
        } else {
            @Suppress("DEPRECATION")
            val listener = object : PhoneStateListener() {
                @Deprecated("Deprecated in Java")
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    handleCallState(state)
                }
            }
            legacyPhoneListener = listener
            @Suppress("DEPRECATION")
            runCatching { tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE) }
        }
    }

    private fun handleCallState(callState: Int) {
        val active = callState != TelephonyManager.CALL_STATE_IDLE
        _state.value = _state.value.copy(micYieldedForCall = active)
        if (active) {
            interruptAllVoice()
            _state.value = _state.value.copy(lastStatus = "Phone call active — mic yielded automatically.")
        } else {
            _state.value = _state.value.copy(lastStatus = "Call ended — Voice Engine ready.")
        }
        if (!active) {
            mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, 800L)
        }
    }

    /**
     * Captures 3s PCM using Layer 1 (BT SCO or Phone Mic),
     * Layer 2 (Android NoiseSuppressor + AcousticEchoCanceler),
     * Layer 3 (On-device Spectral Noise Gate DSP), and saves c[1..13] speaker MFCC voiceprint.
     */
    fun enrollOwnerVoiceSample(environmentLabel: String = "Normal") {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            _state.value = _state.value.copy(lastStatus = "Microphone permission required to enroll voiceprint.")
            return
        }
        if (_state.value.micYieldedForCall) {
            _state.value = _state.value.copy(lastStatus = "Mic yielded during active call.")
            return
        }

        stopWakeWordMonitor()
        scope.launch {
            delay(100)
            _state.value = _state.value.copy(
                isRecordingVoiceprint = true,
                lastStatus = "Speak clearly for 3 seconds (e.g. 'হ্যালো ক্ল, আমার কথা শোনো')..."
            )
            val result = withContext(Dispatchers.IO) {
                captureFilteredPcmAndMfcc(durationMs = 3000)
            }
            result.onSuccess { (mfcc, nsAvail, aecAvail) ->
                val parts = loadVoiceprintParts().toMutableList()
                val partNum = parts.size + 1
                parts.add(
                    VoiceprintPart(
                        id = "mic_${System.currentTimeMillis()}",
                        label = "Mic #$partNum ($environmentLabel)",
                        durationSec = 3,
                        vectors = listOf(mfcc),
                        createdAt = System.currentTimeMillis()
                    )
                )
                saveVoiceprintParts(parts)
                vaultManager.setVoiceprintSchemaVersion(VOICEPRINT_SCHEMA_V2)
                refreshEnrolledCount()
                _state.value = _state.value.copy(
                    isRecordingVoiceprint = false,
                    hardwareNsAvailable = nsAvail,
                    hardwareAecAvailable = aecAvail,
                    lastVoiceLockPassed = true,
                    lastMatchConfidence = 1.0f,
                    lastStatus = "Owner Voice Locked! (${parts.size} parts / ${_state.value.enrolledSamplesCount} segments | ENC NS=$nsAvail AEC=$aecAvail)"
                )
                memoryManager.logActivity("VoiceEngine", "EnrollVoice", "Saved Mic #$partNum ($environmentLabel)")
            }.onFailure { err ->
                _state.value = _state.value.copy(
                    isRecordingVoiceprint = false,
                    lastStatus = "Enrollment failed: ${err.message}"
                )
            }
            mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, 400L)
        }
    }

    fun importAudioVoiceprintFromUri(audioUri: Uri, label: String = "Uploaded Audio") {
        importAudioVoiceprintsFromUris(listOf(audioUri), customPrefix = label)
    }

    /**
     * Imports 1, 5, 7, 10, or unlimited owner voice clips sequentially without deleting earlier parts.
     * Decodes each audio file via MediaExtractor + MediaCodec -> 16kHz mono PCM -> Adaptive ENC -> MFCC parts.
     */
    fun importAudioVoiceprintsFromUris(uris: List<Uri>, customPrefix: String? = null) {
        if (uris.isEmpty() || _state.value.isRecordingVoiceprint || _state.value.isBatchImporting) return
        stopWakeWordMonitor()
        scope.launch {
            delay(80)
            _state.value = _state.value.copy(
                isRecordingVoiceprint = true,
                isBatchImporting = true,
                importProgressLabel = "Preparing ${uris.size} voice file(s)...",
                lastStatus = "Analyzing ${uris.size} owner voice file(s) with ENC..."
            )
            val parts = loadVoiceprintParts().toMutableList()
            var importedParts = 0
            var importedSegments = 0
            val failures = mutableListOf<String>()

            uris.forEachIndexed { idx, uri ->
                val displayName = resolveUriFileName(uri) ?: (customPrefix ?: "Clip ${idx + 1}")
                _state.value = _state.value.copy(
                    importProgressLabel = "Tracking part ${idx + 1} of ${uris.size}: $displayName"
                )
                val res = withContext(Dispatchers.IO) {
                    decodeAudioSegmentsMfcc(uri)
                }
                res.onSuccess { (segments, durationSec) ->
                    val partNum = parts.size + 1
                    val shortName = displayName.substringBeforeLast('.').take(24).ifBlank { "Clip" }
                    parts.add(
                        VoiceprintPart(
                            id = "part_${System.currentTimeMillis()}_$idx",
                            label = "Part #$partNum: $shortName",
                            durationSec = durationSec,
                            vectors = segments,
                            createdAt = System.currentTimeMillis()
                        )
                    )
                    importedParts++
                    importedSegments += segments.size
                }.onFailure { err ->
                    failures.add("$displayName (${err.message ?: "error"})")
                }
            }

            if (importedParts > 0) {
                // Keep all newest parts if total vectors exceed MAX_TOTAL_VOICEPRINT_VECTORS
                var totalVecs = parts.sumOf { it.vectors.size }
                while (totalVecs > MAX_TOTAL_VOICEPRINT_VECTORS && parts.size > 1) {
                    val dropped = parts.removeAt(0)
                    totalVecs -= dropped.vectors.size
                }
                saveVoiceprintParts(parts)
                vaultManager.setVoiceprintSchemaVersion(VOICEPRINT_SCHEMA_V2)
                refreshEnrolledCount()
                val failNote = if (failures.isNotEmpty()) " (${failures.size} skipped)" else ""
                _state.value = _state.value.copy(
                    isRecordingVoiceprint = false,
                    isBatchImporting = false,
                    importProgressLabel = "",
                    lastVoiceLockPassed = true,
                    lastMatchConfidence = 1.0f,
                    lastStatus = "Added $importedParts voice part(s) (+$importedSegments segments). Total: ${parts.size} parts$failNote"
                )
                memoryManager.logActivity(
                    "VoiceEngine",
                    "ImportAudioVoiceprints",
                    "Imported $importedParts parts ($importedSegments MFCC segments); total ${parts.size} parts"
                )
            } else {
                _state.value = _state.value.copy(
                    isRecordingVoiceprint = false,
                    isBatchImporting = false,
                    importProgressLabel = "",
                    lastStatus = "Voice import failed: ${failures.firstOrNull() ?: "No speech detected"}"
                )
            }
            mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, 450L)
        }
    }

    private fun resolveUriFileName(uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun decodeAudioSegmentsMfcc(audioUri: Uri): Result<Pair<List<FloatArray>, Int>> = runCatching {
        val pfd = context.contentResolver.openFileDescriptor(audioUri, "r")
            ?: error("Could not open audio file.")
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(pfd.fileDescriptor)
            var trackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    trackFormat = fmt
                    break
                }
            }
            require(trackIndex >= 0 && trackFormat != null) { "No audio track found in file." }
            extractor.selectTrack(trackIndex)

            val mime = trackFormat.getString(MediaFormat.KEY_MIME)!!
            val srcRate = trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
            val srcChannels = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            } else 1
            val durationUs = if (trackFormat.containsKey(MediaFormat.KEY_DURATION)) {
                trackFormat.getLong(MediaFormat.KEY_DURATION)
            } else 0L

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(trackFormat, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var currentOutRate = srcRate
            var currentChannels = srcChannels

            val segmentSamples = SAMPLE_RATE * 3 // 3-second analysis windows
            val segmentBuf = ShortArray(segmentSamples)
            var segFill = 0
            val extractedVectors = mutableListOf<FloatArray>()
            var resamplePhase = 0.0
            var totalDecodedSamples16k = 0L
            // Cap decoded processing to 20 minutes (1200s) to protect memory/time
            val maxSamples16k = 1200L * SAMPLE_RATE
            var idleTries = 0

            while (!outputDone && totalDecodedSamples16k < maxSamples16k) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val pts = extractor.sampleTime
                                codec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (inputDone) {
                            idleTries++
                            if (idleTries > 200) break
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        idleTries = 0
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            currentOutRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            currentChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                    }
                    outIdx >= 0 -> {
                        idleTries = 0
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val shortBuf = outBuf.order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            val pcm = ShortArray(shortBuf.remaining())
                            shortBuf.get(pcm)

                            val frameCount = pcm.size / currentChannels
                            val step = currentOutRate.toDouble() / SAMPLE_RATE.toDouble()
                            while (resamplePhase < frameCount) {
                                val frameIdx = resamplePhase.toInt()
                                var monoSum = 0
                                val base = frameIdx * currentChannels
                                for (ch in 0 until currentChannels) {
                                    monoSum += pcm[base + ch].toInt()
                                }
                                val monoSample = (monoSum / currentChannels).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                                segmentBuf[segFill++] = monoSample
                                totalDecodedSamples16k++

                                if (segFill >= segmentSamples) {
                                    val cleaned = applySpectralNoiseGate(segmentBuf)
                                    val (vec, voicedFrames) = computeMfccWithFrameCount(cleaned)
                                    if (voicedFrames >= 10) {
                                        extractedVectors.add(vec)
                                    }
                                    segFill = 0
                                }
                                resamplePhase += step
                            }
                            resamplePhase -= frameCount
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            if (segFill >= SAMPLE_RATE) {
                val tail = segmentBuf.copyOf(segFill)
                val cleaned = applySpectralNoiseGate(tail)
                val (vec, voicedFrames) = computeMfccWithFrameCount(cleaned)
                if (voicedFrames >= 6) {
                    extractedVectors.add(vec)
                }
            }

            require(extractedVectors.isNotEmpty()) {
                "No clear voice speech detected in the audio file."
            }

            // Pick up to 11 evenly spread segments across the whole recording + 1 centroid vector
            val selected = if (extractedVectors.size <= 11) {
                extractedVectors.toMutableList()
            } else {
                val step = extractedVectors.size.toDouble() / 11.0
                (0 until 11).map { k -> extractedVectors[(k * step).toInt().coerceIn(0, extractedVectors.lastIndex)] }.toMutableList()
            }

            // Compute normalized centroid of all voiced segments so long 10-15m voice stays rock-solid
            val centroid = FloatArray(MFCC_COEFFS)
            extractedVectors.forEach { v ->
                for (i in centroid.indices) centroid[i] += v[i]
            }
            var normSq = 0f
            for (v in centroid) normSq += v * v
            val denom = sqrt(normSq).coerceAtLeast(1e-6f)
            for (i in centroid.indices) centroid[i] /= denom
            selected.add(centroid)

            val durSec = ((durationUs / 1_000_000L).takeIf { it > 0 } ?: (totalDecodedSamples16k / SAMPLE_RATE)).toInt()
            selected to durSec
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
            runCatching { pfd.close() }
        }
    }

    fun verifyOwnerVoiceGate() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            _state.value = _state.value.copy(lastStatus = "Microphone permission required for voice verification.")
            return
        }
        val enrolled = loadVoiceprints()
        if (enrolled.isEmpty()) {
            _state.value = _state.value.copy(lastStatus = "Enroll at least one owner voice sample first.")
            return
        }
        stopWakeWordMonitor()
        scope.launch {
            delay(100)
            _state.value = _state.value.copy(
                isRecordingVoiceprint = true,
                lastStatus = "Speak for 2 seconds to verify 100% Owner Voice Lock..."
            )
            val result = withContext(Dispatchers.IO) { captureFilteredPcmAndMfcc(durationMs = 2000) }
            result.onSuccess { (sampleMfcc, nsAvail, aecAvail) ->
                val bestSim = enrolled.maxOf { cosineSimilarity(it, sampleMfcc) }
                val passed = bestSim >= VOICE_MATCH_THRESHOLD
                _state.value = _state.value.copy(
                    isRecordingVoiceprint = false,
                    hardwareNsAvailable = nsAvail,
                    hardwareAecAvailable = aecAvail,
                    lastMatchConfidence = bestSim,
                    lastVoiceLockPassed = passed,
                    lastStatus = if (passed) {
                        "Owner Voice Lock PASSED (${(bestSim * 100).toInt()}% match)."
                    } else {
                        "Voice Lock REJECTED (${(bestSim * 100).toInt()}% < ${(VOICE_MATCH_THRESHOLD * 100).toInt()}%)."
                    }
                )
            }.onFailure { err ->
                _state.value = _state.value.copy(
                    isRecordingVoiceprint = false,
                    lastStatus = "Verification error: ${err.message}"
                )
            }
            mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, 400L)
        }
    }

    fun startHandsFreeListening(
        languageTag: String = "bn-BD",
        fromWakeMonitor: Boolean = false,
        skipWakeWordCheck: Boolean = false,
        fromConversationLoop: Boolean = false
    ) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            _state.value = _state.value.copy(lastStatus = "Grant Microphone permission in Health tab first.")
            return
        }
        if (_state.value.micYieldedForCall || _state.value.micYieldedForExternalApp || isExternalWebViewMicActive) {
            _state.value = _state.value.copy(lastStatus = "Mic paused silently while call or another app/website uses mic.")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            _state.value = _state.value.copy(lastStatus = "Google Speech Recognition service unavailable on device.")
            return
        }
        if ((fromWakeMonitor || fromConversationLoop) && _state.value.isListeningSpeech) return

        val hadWakeActive = wakeMonitorJob?.isActive == true
        stopWakeWordMonitor()

        scope.launch {
            if (hadWakeActive) delay(30)

            // Silent Always-On: NEVER grab transient audio focus or toggle BT SCO here so audio never ducks/silences or beeps!
            if (!_state.value.silentAlwaysOn) {
                requestTransientAudioFocus()
            }
            audioManager.mode = AudioManager.MODE_NORMAL

            if (!fromWakeMonitor && !fromConversationLoop) {
                consecutiveFollowUpMisses = 0
            }

            isClawSpeechRecognizerActive = true
            speechRecognizer?.destroy()
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        _state.value = _state.value.copy(
                            isListeningSpeech = true,
                            isConversationActive = fromConversationLoop || skipWakeWordCheck,
                            lastStatus = when {
                                fromConversationLoop -> "শুনছি বস... (বলুন)"
                                fromWakeMonitor && !skipWakeWordCheck -> "কথা শুনছি..."
                                else -> "শুনছি ($languageTag)..."
                            }
                        )
                    }

                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {
                        _state.value = _state.value.copy(isListeningSpeech = false)
                    }

                    override fun onError(error: Int) {
                        _state.value = _state.value.copy(isListeningSpeech = false)
                        mainHandler.postDelayed({ isClawSpeechRecognizerActive = false }, 250L)
                        abandonAudioFocus()

                        if (fromConversationLoop &&
                            (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                        ) {
                            consecutiveFollowUpMisses++
                            if (consecutiveFollowUpMisses < 1) {
                                mainHandler.postDelayed({
                                    startHandsFreeListening(
                                        languageTag = languageTag,
                                        fromWakeMonitor = true,
                                        skipWakeWordCheck = true,
                                        fromConversationLoop = true
                                    )
                                }, 350L)
                                return
                            }
                            _state.value = _state.value.copy(
                                isConversationActive = false,
                                lastStatus = "Standby — ডাকলে আবার সাড়া দেব (Owner Voice Lock)"
                            )
                            mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, 450L)
                            return
                        }

                        _state.value = _state.value.copy(
                            isConversationActive = false,
                            lastStatus = if (fromWakeMonitor && !skipWakeWordCheck) {
                                "Wake Standby — call 'Claw' / 'হ্যালো' / 'শুনছো'"
                            } else {
                                "SpeechRecognizer error code $error"
                            }
                        )
                        val cooldownMs = if (fromWakeMonitor && !skipWakeWordCheck) 900L else 600L
                        mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, cooldownMs)
                    }

                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        val raw = matches.firstOrNull().orEmpty()
                        val normalized = memoryManager.normalizeBanglish(raw)
                        mainHandler.postDelayed({ isClawSpeechRecognizerActive = false }, 250L)
                        _state.value = _state.value.copy(
                            isListeningSpeech = false,
                            lastTranscript = normalized,
                            lastStatus = "Heard: $normalized"
                        )
                        abandonAudioFocus()

                        if (isInterruptPhrase(normalized)) {
                            interruptAllVoice()
                            return
                        }

                        if (fromWakeMonitor && !skipWakeWordCheck) {
                            val matchedWake = matches.firstOrNull { containsWakeWord(memoryManager.normalizeBanglish(it)) }
                            val enrolled = loadVoiceprints()
                            // If owner voiceprint already passed on audio DSP, allow direct command even without strict wake prefix, OR check wake phrase when unlocked
                            val acceptDirectly = _state.value.voiceLockEnabled && enrolled.isNotEmpty() && _state.value.lastVoiceLockPassed == true
                            if (matchedWake == null && !acceptDirectly) {
                                _state.value = _state.value.copy(
                                    lastStatus = "Ignored speech without wake word."
                                )
                                mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, 700L)
                                return
                            }
                            val baseText = matchedWake ?: raw
                            val cleanedCommand = stripWakeWords(memoryManager.normalizeBanglish(baseText))
                            consecutiveFollowUpMisses = 0
                            _state.value = _state.value.copy(isConversationActive = true)
                            if (cleanedCommand.isBlank()) {
                                speak("হ্যাঁ বস, বলুন!", autoListenAfterSpeak = true)
                            } else {
                                onRecognizedCommandCallback?.invoke(cleanedCommand, _state.value.continuousConversationEnabled)
                            }
                        } else if (normalized.isNotBlank()) {
                            consecutiveFollowUpMisses = 0
                            _state.value = _state.value.copy(isConversationActive = true)
                            onRecognizedCommandCallback?.invoke(normalized, _state.value.continuousConversationEnabled)
                        } else {
                            _state.value = _state.value.copy(isConversationActive = false)
                            mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, 500L)
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull().orEmpty()
                        if (isInterruptPhrase(memoryManager.normalizeBanglish(partial))) {
                            interruptAllVoice()
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 850L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 650L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 950L)
            }
            speechRecognizer?.startListening(intent)
        }
    }

    fun handleMediaButtonHook(): Boolean {
        if (_state.value.isListeningSpeech || _state.value.isSpeaking) {
            interruptAllVoice()
        } else {
            startHandsFreeListening("bn-BD", fromWakeMonitor = false, skipWakeWordCheck = true)
        }
        return true
    }

    fun speak(text: String, autoListenAfterSpeak: Boolean = false) {
        val shouldContinue = autoListenAfterSpeak && _state.value.continuousConversationEnabled
        if (_state.value.micYieldedForExternalApp || _state.value.micYieldedForCall || isExternalWebViewMicActive) {
            return
        }
        if (!ttsReady || text.isBlank()) {
            if (shouldContinue) {
                startHandsFreeListening(
                    languageTag = "bn-BD",
                    fromWakeMonitor = true,
                    skipWakeWordCheck = true,
                    fromConversationLoop = true
                )
            } else {
                mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, 450L)
            }
            return
        }
        stopWakeWordMonitor()
        pendingAutoListenAfterSpeak = shouldContinue
        val hasBengali = text.any { it in '\u0980'..'\u09FF' }
        val targetLocale = if (hasBengali) Locale.forLanguageTag("bn-BD") else Locale.US
        tts?.language = targetLocale
        audioManager.mode = AudioManager.MODE_NORMAL
        if (!_state.value.silentAlwaysOn) {
            requestTransientAudioFocus()
        }
        _state.value = _state.value.copy(isSpeaking = true)
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "clawos_${System.currentTimeMillis()}")
    }

    fun interruptAllVoice() {
        pendingAutoListenAfterSpeak = false
        consecutiveFollowUpMisses = 0
        isClawSpeechRecognizerActive = false
        activeVoiceJob?.cancel()
        runCatching {
            speechRecognizer?.stopListening()
            speechRecognizer?.cancel()
        }
        runCatching { tts?.stop() }
        abandonAudioFocus()
        _state.value = _state.value.copy(
            isListeningSpeech = false,
            isSpeaking = false,
            isConversationActive = false,
            lastStatus = "Stopped immediately by owner."
        )
        mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, 600L)
    }

    private fun containsWakeWord(text: String): Boolean {
        if (text.isBlank()) return false
        val lower = text.lowercase(Locale.US)
        val extraFromVault = vaultManager.getWakeWordsCsv()
            .split(",")
            .map { it.trim().lowercase(Locale.US) }
            .filter { it.isNotBlank() }
        val builtIn = listOf(
            "claw", "clawos", "claws", "close", "hey claw", "hello claw",
            "jarvis", "boss", "hello", "ক্ল", "ক্লওস", "হ্যালো", "হেলো",
            "শুনছো", "শোনো", "এই যে", "বস"
        )
        return (builtIn + extraFromVault).distinct().any { phrase ->
            lower.contains(phrase) || text.contains(phrase)
        }
    }

    private fun stripWakeWords(text: String): String {
        var cleaned = text.trim()
        val prefixes = listOf(
            "hey clawos", "hello clawos", "hey claw", "hello claw", "clawos", "claw", "claws",
            "jarvis", "hello", "boss", "হ্যালো ক্ল", "হেলো ক্ল", "এই যে ক্ল", "হ্যালো", "হেলো",
            "ক্লওস", "ক্ল", "শুনছো", "শোনো", "এই যে", "বস"
        )
        for (p in prefixes) {
            if (cleaned.lowercase(Locale.US).startsWith(p)) {
                cleaned = cleaned.substring(p.length).trim(' ', ',', ':', '-', '।')
            }
        }
        return cleaned.trim()
    }

    fun connectGeminiLiveSession() {
        val apiKey = aiRouterManager.getFirstGeminiKey()
        if (apiKey.isNullOrBlank()) {
            _state.value = _state.value.copy(lastStatus = "Configure a Gemini API key in Settings to start Gemini Live.")
            return
        }
        disconnectGeminiLiveSession()
        val wsUrl =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val request = Request.Builder().url(wsUrl).build()
        geminiLiveSocket = okHttp.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val setupMsg = JSONObject().apply {
                    put("setup", JSONObject().apply {
                        put("model", "models/gemini-2.0-flash-exp")
                        put("generationConfig", JSONObject().apply {
                            put("responseModalities", JSONArray().put("TEXT"))
                        })
                    })
                }
                webSocket.send(setupMsg.toString())
                _state.value = _state.value.copy(
                    geminiLiveConnected = true,
                    lastStatus = "Gemini Live WebSocket connected."
                )
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching {
                    val obj = JSONObject(text)
                    val serverContent = obj.optJSONObject("serverContent") ?: return
                    val modelTurn = serverContent.optJSONObject("modelTurn") ?: return
                    val parts = modelTurn.optJSONArray("parts") ?: return
                    val sb = StringBuilder()
                    for (i in 0 until parts.length()) {
                        sb.append(parts.getJSONObject(i).optString("text"))
                    }
                    val reply = sb.toString().trim()
                    if (reply.isNotEmpty()) {
                        mainHandler.post {
                            _state.value = _state.value.copy(lastTranscript = reply)
                            speak(reply, autoListenAfterSpeak = true)
                        }
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                _state.value = _state.value.copy(
                    geminiLiveConnected = false,
                    lastStatus = "Gemini Live closed: ${t.message}"
                )
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                _state.value = _state.value.copy(geminiLiveConnected = false)
            }
        })
    }

    fun sendTextToGeminiLive(text: String) {
        val ws = geminiLiveSocket ?: return
        val payload = JSONObject().apply {
            put("clientContent", JSONObject().apply {
                put("turns", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().put("text", text)))
                }))
                put("turnComplete", true)
            })
        }
        ws.send(payload.toString())
    }

    fun disconnectGeminiLiveSession() {
        geminiLiveSocket?.close(1000, "Owner closed session")
        geminiLiveSocket = null
        _state.value = _state.value.copy(geminiLiveConnected = false)
    }

    private fun isInterruptPhrase(text: String): Boolean {
        val lower = text.lowercase(Locale.US).trim()
        return lower == "stop" || lower == "cancel" || lower == "thamo" || lower == "bye" ||
            lower.contains("stop listening") || text.contains("থামো") || text.contains("চুপ")
    }

    private fun requestTransientAudioFocus() {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs)
            .build()
        audioFocusRequest = req
        audioManager.requestAudioFocus(req)
    }

    private fun abandonAudioFocus() {
        audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        audioFocusRequest = null
    }

    private fun captureFilteredPcmAndMfcc(durationMs: Int): Result<Triple<FloatArray, Boolean, Boolean>> = runCatching {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )
        val sessionId = recorder.audioSessionId
        ownAudioSessionIds.add(sessionId)

        var ns: NoiseSuppressor? = null
        var aec: AcousticEchoCanceler? = null
        var nsAvail = false
        var aecAvail = false

        try {
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
                nsAvail = ns != null
            }
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
                aecAvail = aec != null
            }

            val totalSamples = (SAMPLE_RATE * durationMs) / 1000
            val captured = ShortArray(totalSamples)
            recorder.startRecording()
            var offset = 0
            while (offset < totalSamples) {
                val read = recorder.read(captured, offset, minOf(1024, totalSamples - offset))
                if (read > 0) offset += read else break
            }
            recorder.stop()

            val cleaned = applySpectralNoiseGate(captured)
            val (mfcc, frames) = computeMfccWithFrameCount(cleaned)
            require(frames >= 6) { "No clear speech detected — please speak closer to the mic." }
            Triple(mfcc, nsAvail, aecAvail)
        } finally {
            runCatching { ns?.release() }
            runCatching { aec?.release() }
            runCatching { recorder.release() }
            ownAudioSessionIds.remove(sessionId)
        }
    }

    /**
     * Adaptive Environmental Noise Cancellation (ENC):
     * 1) DC offset removal + high-frequency pre-emphasis
     * 2) Sub-frame (256-sample) 25th-percentile stationary noise-floor estimation
     * 3) Frame-level noise attenuation & soft spectral threshold gating
     */
    private fun applySpectralNoiseGate(samples: ShortArray): FloatArray {
        if (samples.isEmpty()) return FloatArray(0)
        var dcSum = 0.0
        for (s in samples) dcSum += s / 32768.0
        val dcMean = (dcSum / samples.size).toFloat()

        val out = FloatArray(samples.size)
        var prev = 0f
        for (i in samples.indices) {
            val f = (samples[i] / 32768f) - dcMean
            val preEmph = f - 0.97f * prev
            prev = f
            out[i] = preEmph
        }

        val win = 256
        val numWins = (out.size + win - 1) / win
        val winRms = FloatArray(numWins)
        for (w in 0 until numWins) {
            val start = w * win
            val end = minOf(out.size, start + win)
            var sumSq = 0.0
            for (i in start until end) sumSq += out[i] * out[i]
            winRms[w] = sqrt(sumSq / (end - start).coerceAtLeast(1)).toFloat()
        }
        val sortedRms = winRms.sortedArray()
        val noiseFloor = sortedRms[(sortedRms.size * 0.25f).toInt().coerceIn(0, sortedRms.lastIndex)]
            .coerceIn(0.003f, 0.045f)
        val frameGate = maxOf(noiseFloor * 1.85f, 0.008f)

        for (w in 0 until numWins) {
            val start = w * win
            val end = minOf(out.size, start + win)
            if (winRms[w] < frameGate) {
                for (i in start until end) out[i] *= 0.08f
            } else {
                val sampleGate = noiseFloor * 0.9f
                for (i in start until end) {
                    if (kotlin.math.abs(out[i]) < sampleGate) out[i] *= 0.20f
                }
            }
        }
        return out
    }

    /**
     * Computes speaker vocal-tract MFCC signature using cepstral coefficients c[1..MFCC_COEFFS]
     * (excluding c[0] DC log-energy so loudness doesn't falsely match strangers).
     */
    private fun computeMfccWithFrameCount(signal: FloatArray): Pair<FloatArray, Int> {
        val frameSize = 512
        val hop = 256
        val melBands = 22
        val acc = FloatArray(MFCC_COEFFS)
        var frames = 0
        val hamming = FloatArray(frameSize) { n ->
            (0.54 - 0.46 * cos(2.0 * PI * n / (frameSize - 1))).toFloat()
        }

        var start = 0
        while (start + frameSize <= signal.size) {
            val real = DoubleArray(frameSize)
            val imag = DoubleArray(frameSize)
            var frameEnergy = 0.0
            for (i in 0 until frameSize) {
                val v = (signal[start + i] * hamming[i]).toDouble()
                real[i] = v
                frameEnergy += v * v
            }
            if (frameEnergy > 0.004) {
                fftRadix2(real, imag)
                val mag = DoubleArray(frameSize / 2 + 1) { k ->
                    real[k] * real[k] + imag[k] * imag[k]
                }
                val melEnergies = computeMelFilterbank(mag, melBands)
                for (c in 1..MFCC_COEFFS) {
                    var sum = 0.0
                    for (m in 0 until melBands) {
                        sum += ln(melEnergies[m] + 1e-6) * cos(PI * c * (m + 0.5) / melBands)
                    }
                    acc[c - 1] += sum.toFloat()
                }
                frames++
            }
            start += hop
        }

        if (frames > 0) {
            for (c in acc.indices) acc[c] /= frames.toFloat()
        }
        var norm = 0f
        for (v in acc) norm += v * v
        val denom = sqrt(norm).coerceAtLeast(1e-6f)
        return FloatArray(acc.size) { i -> acc[i] / denom } to frames
    }

    private fun computeMelFilterbank(powerSpec: DoubleArray, numBands: Int): DoubleArray {
        val fMinMel = 0.0
        val fMaxMel = 2595.0 * kotlin.math.log10(1.0 + (SAMPLE_RATE / 2.0) / 700.0)
        val melPoints = DoubleArray(numBands + 2) { i ->
            fMinMel + (fMaxMel - fMinMel) * i / (numBands + 1)
        }
        val binIndices = IntArray(numBands + 2) { i ->
            val hz = 700.0 * (10.0.pow(melPoints[i] / 2595.0) - 1.0)
            ((powerSpec.size - 1) * 2 * hz / SAMPLE_RATE).toInt().coerceIn(0, powerSpec.size - 1)
        }
        val energies = DoubleArray(numBands)
        for (m in 1..numBands) {
            val left = binIndices[m - 1]
            val center = binIndices[m]
            val right = binIndices[m + 1]
            var sum = 0.0
            for (k in left..center) {
                val w = if (center > left) (k - left).toDouble() / (center - left) else 1.0
                sum += powerSpec[k] * w
            }
            for (k in center..right) {
                val w = if (right > center) (right - k).toDouble() / (right - center) else 1.0
                sum += powerSpec[k] * w
            }
            energies[m - 1] = sum
        }
        return energies
    }

    private fun fftRadix2(real: DoubleArray, imag: DoubleArray) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wlenRe = cos(ang)
            val wlenIm = sin(ang)
            var i = 0
            while (i < n) {
                var wRe = 1.0
                var wIm = 0.0
                for (k in 0 until len / 2) {
                    val uRe = real[i + k]
                    val uIm = imag[i + k]
                    val vRe = real[i + k + len / 2] * wRe - imag[i + k + len / 2] * wIm
                    val vIm = real[i + k + len / 2] * wIm + imag[i + k + len / 2] * wRe
                    real[i + k] = uRe + vRe
                    imag[i + k] = uIm + vIm
                    real[i + k + len / 2] = uRe - vRe
                    imag[i + k + len / 2] = uIm - vIm
                    val nextRe = wRe * wlenRe - wIm * wlenIm
                    wIm = wRe * wlenIm + wIm * wlenRe
                    wRe = nextRe
                }
                i += len
            }
            len = len shl 1
        }
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size) return 0f
        var dot = 0f
        var normA = 0f
        var normB = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
            normA += a[i] * a[i]
            normB += b[i] * b[i]
        }
        val denom = sqrt(normA) * sqrt(normB)
        return if (denom > 1e-6f) (dot / denom).coerceIn(-1f, 1f) else 0f
    }

    private fun migrateLegacyVoiceprintsIfNeeded() {
        val partsRaw = vaultManager.getVoiceprintPartsJson()
        if (partsRaw != "[]" && partsRaw.length > 4) return
        val legacyRaw = vaultManager.getVoiceprintsJson()
        if (legacyRaw == "[]" || legacyRaw.length <= 4) return
        val legacyVecs = runCatching {
            val arr = JSONArray(legacyRaw)
            (0 until arr.length()).map { i ->
                val vec = arr.getJSONArray(i)
                FloatArray(vec.length()) { j -> vec.getDouble(j).toFloat() }
            }
        }.getOrElse { emptyList() }
        if (legacyVecs.isNotEmpty()) {
            saveVoiceprintParts(
                listOf(
                    VoiceprintPart(
                        id = "migrated_1",
                        label = "Enrolled Voice #1",
                        durationSec = legacyVecs.size * 3,
                        vectors = legacyVecs,
                        createdAt = System.currentTimeMillis()
                    )
                )
            )
        }
    }

    private fun loadVoiceprintParts(): List<VoiceprintPart> {
        val raw = vaultManager.getVoiceprintPartsJson()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                val vecsArr = obj.getJSONArray("vectors")
                val vecs = (0 until vecsArr.length()).map { vIdx ->
                    val jv = vecsArr.getJSONArray(vIdx)
                    FloatArray(jv.length()) { j -> jv.getDouble(j).toFloat() }
                }
                VoiceprintPart(
                    id = obj.getString("id"),
                    label = obj.getString("label"),
                    durationSec = obj.optInt("durationSec", 3),
                    vectors = vecs,
                    createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                )
            }
        }.getOrElse { emptyList() }
    }

    private fun saveVoiceprintParts(parts: List<VoiceprintPart>) {
        val arr = JSONArray()
        val flat = mutableListOf<FloatArray>()
        parts.forEach { part ->
            val vecsArr = JSONArray()
            part.vectors.forEach { vec ->
                flat.add(vec)
                val jv = JSONArray()
                vec.forEach { jv.put(it.toDouble()) }
                vecsArr.put(jv)
            }
            arr.put(
                JSONObject().apply {
                    put("id", part.id)
                    put("label", part.label)
                    put("durationSec", part.durationSec)
                    put("createdAt", part.createdAt)
                    put("vectors", vecsArr)
                }
            )
        }
        vaultManager.saveVoiceprintPartsJson(arr.toString())
        saveVoiceprints(flat)
    }

    private fun loadVoiceprints(): List<FloatArray> {
        val fromParts = loadVoiceprintParts().flatMap { it.vectors }
        if (fromParts.isNotEmpty()) return fromParts
        val raw = vaultManager.getVoiceprintsJson()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val vec = arr.getJSONArray(i)
                FloatArray(vec.length()) { j -> vec.getDouble(j).toFloat() }
            }
        }.getOrElse { emptyList() }
    }

    private fun saveVoiceprints(list: List<FloatArray>) {
        val arr = JSONArray()
        list.forEach { vec ->
            val jv = JSONArray()
            vec.forEach { jv.put(it.toDouble()) }
            arr.put(jv)
        }
        vaultManager.saveVoiceprintsJson(arr.toString())
    }

    fun release() {
        stopWakeWordMonitor()
        externalPollJob?.cancel()
        externalResumeJob?.cancel()
        runCatching { audioManager.unregisterAudioDeviceCallback(audioDeviceCallback) }
        runCatching { audioManager.unregisterAudioRecordingCallback(audioRecordingCallback) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (telephonyCallback as? TelephonyCallback)?.let {
                runCatching { telephonyManager?.unregisterTelephonyCallback(it) }
            }
        } else {
            @Suppress("DEPRECATION")
            legacyPhoneListener?.let {
                @Suppress("DEPRECATION")
                runCatching { telephonyManager?.listen(it, PhoneStateListener.LISTEN_NONE) }
            }
        }
        disconnectGeminiLiveSession()
        speechRecognizer?.destroy()
        tts?.shutdown()
    }
}
