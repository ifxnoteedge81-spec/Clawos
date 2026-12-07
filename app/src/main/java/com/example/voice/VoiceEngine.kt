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
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

data class VoiceEngineState(
    val isRecordingVoiceprint: Boolean = false,
    val isListeningSpeech: Boolean = false,
    val isSpeaking: Boolean = false,
    val bluetoothScoConnected: Boolean = false,
    val handsFreeWakeEnabled: Boolean = true,
    val isWakeMonitorActive: Boolean = false,
    val hardwareNsAvailable: Boolean = false,
    val hardwareAecAvailable: Boolean = false,
    val micYieldedForCall: Boolean = false,
    val voiceLockEnabled: Boolean = true,
    val enrolledSamplesCount: Int = 0,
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
        private const val VOICE_MATCH_THRESHOLD = 0.78f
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

    private var onRecognizedCommandCallback: ((String) -> Unit)? = null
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

    init {
        _state.value = _state.value.copy(
            handsFreeWakeEnabled = vaultManager.isHandsFreeWakeEnabled()
        )
        tts = TextToSpeech(context.applicationContext, this)
        refreshEnrolledCount()
        refreshBluetoothAudioState()
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
        registerCallYieldMonitor()
        ensureWakeMonitorIfReady()
    }

    override fun onInit(status: Int) {
        ttsReady = status == TextToSpeech.SUCCESS
        if (ttsReady) {
            tts?.language = Locale.US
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
                            startHandsFreeListening(
                                languageTag = "bn-BD",
                                fromWakeMonitor = true,
                                skipWakeWordCheck = true
                            )
                        } else {
                            mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, 700L)
                        }
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    mainHandler.post {
                        pendingAutoListenAfterSpeak = false
                        _state.value = _state.value.copy(isSpeaking = false)
                        abandonAudioFocus()
                        mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, 700L)
                    }
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    mainHandler.post {
                        pendingAutoListenAfterSpeak = false
                        _state.value = _state.value.copy(isSpeaking = false)
                        abandonAudioFocus()
                        mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, 700L)
                    }
                }
            })
        }
    }

    fun setOnRecognizedCommandListener(listener: (String) -> Unit) {
        onRecognizedCommandCallback = listener
    }

    fun setVoiceLockEnabled(enabled: Boolean) {
        _state.value = _state.value.copy(voiceLockEnabled = enabled)
    }

    fun setHandsFreeWakeEnabled(enabled: Boolean) {
        vaultManager.setHandsFreeWakeEnabled(enabled)
        _state.value = _state.value.copy(handsFreeWakeEnabled = enabled)
        if (enabled) {
            ensureWakeMonitorIfReady()
        } else {
            stopWakeWordMonitor()
            _state.value = _state.value.copy(lastStatus = "Hands-free Phone Mic wake paused.")
        }
    }

    fun ensureWakeMonitorIfReady() {
        if (!_state.value.handsFreeWakeEnabled) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        if (_state.value.micYieldedForCall || _state.value.isRecordingVoiceprint || _state.value.isListeningSpeech || _state.value.isSpeaking) return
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

            var ns: NoiseSuppressor? = null
            var aec: AcousticEchoCanceler? = null
            var triggeredWakeSpeech = false

            try {
                if (NoiseSuppressor.isAvailable()) {
                    ns = NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
                }
                if (AcousticEchoCanceler.isAvailable()) {
                    aec = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
                }
                recorder.startRecording()
                mainHandler.post {
                    val modeLabel = if (_state.value.bluetoothScoConnected) "Bluetooth Mic" else "Phone Mic"
                    _state.value = _state.value.copy(
                        isWakeMonitorActive = true,
                        lastStatus = "Wake Monitor ON ($modeLabel — call 'Claw' / 'হ্যালো' / 'শুনছো')"
                    )
                }

                val chunk = ShortArray(1280) // 80ms @ 16kHz
                var noiseFloor = 0.012f
                var speechFrames = 0

                while (isActive) {
                    val read = recorder.read(chunk, 0, chunk.size)
                    if (read <= 0) {
                        delay(40)
                        continue
                    }
                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val s = chunk[i] / 32768f
                        sumSq += s * s
                    }
                    val rms = sqrt(sumSq / read).toFloat()
                    noiseFloor = (0.96f * noiseFloor + 0.04f * minOf(rms, noiseFloor * 1.8f + 0.008f))
                        .coerceIn(0.004f, 0.06f)
                    val threshold = maxOf(0.040f, noiseFloor * 3.6f)

                    if (rms >= threshold) {
                        speechFrames++
                        if (speechFrames >= 4) {
                            triggeredWakeSpeech = true
                            break
                        }
                    } else {
                        speechFrames = (speechFrames - 1).coerceAtLeast(0)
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
                mainHandler.post {
                    _state.value = _state.value.copy(isWakeMonitorActive = false)
                    if (triggeredWakeSpeech && _state.value.handsFreeWakeEnabled && !_state.value.micYieldedForCall) {
                        startHandsFreeListening(
                            languageTag = "bn-BD",
                            fromWakeMonitor = true,
                            skipWakeWordCheck = false
                        )
                    }
                }
            }
        }
    }

    fun refreshEnrolledCount() {
        val count = loadVoiceprints().size
        _state.value = _state.value.copy(enrolledSamplesCount = count)
    }

    fun clearVoiceprints() {
        vaultManager.saveVoiceprintsJson("[]")
        _state.value = _state.value.copy(
            enrolledSamplesCount = 0,
            lastMatchConfidence = 0f,
            lastVoiceLockPassed = null,
            lastStatus = "Cleared enrolled owner voiceprints."
        )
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
     * Captures 2.5s PCM using Layer 1 (BT SCO VOICE_COMMUNICATION or Phone Mic),
     * Layer 2 (Android NoiseSuppressor + AcousticEchoCanceler),
     * Layer 3 (On-device Spectral Noise Gate DSP), and saves MFCC voiceprint.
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
            delay(120)
            _state.value = _state.value.copy(
                isRecordingVoiceprint = true,
                lastStatus = "Recording 2.5s owner voice sample ($environmentLabel) with 3-Layer ENC..."
            )
            val result = withContext(Dispatchers.IO) {
                captureFilteredPcmAndMfcc(durationMs = 2500)
            }
            result.onSuccess { (mfcc, nsAvail, aecAvail) ->
                val list = loadVoiceprints().toMutableList()
                list.add(mfcc)
                saveVoiceprints(list)
                _state.value = _state.value.copy(
                    isRecordingVoiceprint = false,
                    hardwareNsAvailable = nsAvail,
                    hardwareAecAvailable = aecAvail,
                    enrolledSamplesCount = list.size,
                    lastStatus = "Enrolled '$environmentLabel' sample (#${list.size}) | NS=$nsAvail AEC=$aecAvail"
                )
                memoryManager.logActivity("VoiceEngine", "EnrollVoice", "Saved $environmentLabel voiceprint (#${list.size})")
            }.onFailure { err ->
                _state.value = _state.value.copy(
                    isRecordingVoiceprint = false,
                    lastStatus = "Enrollment failed: ${err.message}"
                )
            }
            mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, 600L)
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
            delay(120)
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
                        "Voice Lock REJECTED (${(bestSim * 100).toInt()}% < ${(VOICE_MATCH_THRESHOLD * 100).toInt()}%). Use 3-Layer Fail-Safe if sick/hoarse."
                    }
                )
            }.onFailure { err ->
                _state.value = _state.value.copy(
                    isRecordingVoiceprint = false,
                    lastStatus = "Verification error: ${err.message}"
                )
            }
            mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, 600L)
        }
    }

    fun startHandsFreeListening(
        languageTag: String = "bn-BD",
        fromWakeMonitor: Boolean = false,
        skipWakeWordCheck: Boolean = false
    ) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            _state.value = _state.value.copy(lastStatus = "Grant Microphone permission in Health tab first.")
            return
        }
        if (_state.value.micYieldedForCall) {
            _state.value = _state.value.copy(lastStatus = "Cannot listen while phone call is active.")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            _state.value = _state.value.copy(lastStatus = "Google Speech Recognition service unavailable on device.")
            return
        }
        if (fromWakeMonitor && _state.value.isListeningSpeech) return

        val hadWakeActive = wakeMonitorJob?.isActive == true
        stopWakeWordMonitor()

        scope.launch {
            if (hadWakeActive) delay(120)

            requestTransientAudioFocus()
            if (_state.value.bluetoothScoConnected) {
                enableBluetoothScoRouting()
            } else {
                disableBluetoothScoRouting()
            }

            speechRecognizer?.destroy()
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        _state.value = _state.value.copy(
                            isListeningSpeech = true,
                            lastStatus = if (fromWakeMonitor && !skipWakeWordCheck) {
                                "Voice detected — checking wake call..."
                            } else {
                                "Listening ($languageTag)..."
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
                        _state.value = _state.value.copy(
                            isListeningSpeech = false,
                            lastStatus = if (fromWakeMonitor && !skipWakeWordCheck) {
                                "Wake Monitor listening (Phone Mic)..."
                            } else {
                                "SpeechRecognizer error code $error"
                            }
                        )
                        abandonAudioFocus()
                        val cooldownMs = if (fromWakeMonitor && !skipWakeWordCheck) 3_000L else 1_200L
                        mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, cooldownMs)
                    }

                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        val raw = matches.firstOrNull().orEmpty()
                        val normalized = memoryManager.normalizeBanglish(raw)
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
                            if (matchedWake == null) {
                                _state.value = _state.value.copy(
                                    lastStatus = "Ignored background speech (no wake word)."
                                )
                                mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, 2_500L)
                                return
                            }
                            val cleanedCommand = stripWakeWords(memoryManager.normalizeBanglish(matchedWake))
                            if (cleanedCommand.isBlank()) {
                                speak("হ্যাঁ বস, বলুন!", autoListenAfterSpeak = true)
                            } else {
                                onRecognizedCommandCallback?.invoke(cleanedCommand)
                            }
                        } else if (normalized.isNotBlank()) {
                            onRecognizedCommandCallback?.invoke(normalized)
                        } else {
                            mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, 1_200L)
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
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 4)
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
        if (!ttsReady || text.isBlank()) {
            if (autoListenAfterSpeak) {
                startHandsFreeListening("bn-BD", fromWakeMonitor = true, skipWakeWordCheck = true)
            }
            return
        }
        stopWakeWordMonitor()
        pendingAutoListenAfterSpeak = autoListenAfterSpeak
        val hasBengali = text.any { it in '\u0980'..'\u09FF' }
        val targetLocale = if (hasBengali) Locale.forLanguageTag("bn-BD") else Locale.US
        tts?.language = targetLocale
        if (_state.value.bluetoothScoConnected) {
            enableBluetoothScoRouting()
        } else {
            disableBluetoothScoRouting()
            audioManager.mode = AudioManager.MODE_NORMAL
        }
        requestTransientAudioFocus()
        _state.value = _state.value.copy(isSpeaking = true)
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "clawos_${System.currentTimeMillis()}")
    }

    fun interruptAllVoice() {
        pendingAutoListenAfterSpeak = false
        activeVoiceJob?.cancel()
        speechRecognizer?.stopListening()
        speechRecognizer?.cancel()
        tts?.stop()
        abandonAudioFocus()
        _state.value = _state.value.copy(
            isListeningSpeech = false,
            isSpeaking = false,
            lastStatus = "Stopped immediately by owner."
        )
        mainHandler.postDelayed({ ensureWakeMonitorIfReady() }, 1000L)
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
                            speak(reply)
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
        val lower = text.lowercase(Locale.US)
        return lower == "stop" || lower == "cancel" || lower == "thamo" ||
            lower.contains("stop ") || text.contains("থামো")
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

        var ns: NoiseSuppressor? = null
        var aec: AcousticEchoCanceler? = null
        var nsAvail = false
        var aecAvail = false

        try {
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
                nsAvail = ns != null
            }
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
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

            // Layer 3: On-device spectral energy noise gate & pre-emphasis DSP
            val cleaned = applySpectralNoiseGate(captured)
            val mfcc = computeMfccSignature(cleaned)
            Triple(mfcc, nsAvail, aecAvail)
        } finally {
            ns?.release()
            aec?.release()
            recorder.release()
        }
    }

    private fun applySpectralNoiseGate(samples: ShortArray): FloatArray {
        val out = FloatArray(samples.size)
        var prev = 0f
        var energySum = 0.0
        for (i in samples.indices) {
            val f = samples[i] / 32768f
            val preEmph = f - 0.97f * prev
            prev = f
            out[i] = preEmph
            energySum += preEmph * preEmph
        }
        val rms = sqrt(energySum / samples.size.coerceAtLeast(1)).toFloat()
        val gate = (rms * 0.25f).coerceAtLeast(0.008f)
        for (i in out.indices) {
            if (kotlin.math.abs(out[i]) < gate) out[i] *= 0.12f
        }
        return out
    }

    private fun computeMfccSignature(signal: FloatArray): FloatArray {
        val frameSize = 512
        val hop = 256
        val melBands = 20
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
            if (frameEnergy > 0.01) {
                fftRadix2(real, imag)
                val mag = DoubleArray(frameSize / 2 + 1) { k ->
                    real[k] * real[k] + imag[k] * imag[k]
                }
                val melEnergies = computeMelFilterbank(mag, melBands)
                for (c in 0 until MFCC_COEFFS) {
                    var sum = 0.0
                    for (m in 0 until melBands) {
                        sum += ln(melEnergies[m] + 1e-6) * cos(PI * c * (m + 0.5) / melBands)
                    }
                    acc[c] += sum.toFloat()
                }
                frames++
            }
            start += hop
        }

        if (frames > 0) {
            for (c in acc.indices) acc[c] /= frames.toFloat()
        }
        // L2 normalize for cosine similarity
        var norm = 0f
        for (v in acc) norm += v * v
        val denom = sqrt(norm).coerceAtLeast(1e-6f)
        return FloatArray(acc.size) { i -> acc[i] / denom }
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

    private fun loadVoiceprints(): List<FloatArray> {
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
        runCatching { audioManager.unregisterAudioDeviceCallback(audioDeviceCallback) }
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
