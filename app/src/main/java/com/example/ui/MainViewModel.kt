package com.example.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.AppContainer
import com.example.ai.AgentExecutionResult
import com.example.ai.LocalLlmModelSpec
import com.example.ai.LocalLlmState
import com.example.ai.NetworkStatus
import com.example.ai.PendingActionPlan
import com.example.core.AIProviderConfig
import com.example.core.CrashRecord
import com.example.core.OwnerVaultProfile
import com.example.core.ProviderProtocol
import com.example.core.ProviderTier
import com.example.data.ActivityLogEntity
import com.example.data.TranscriptEntity
import com.example.memory.ContactMatch
import com.example.memory.MemoryFilesSnapshot
import com.example.memory.OwnerIdentityTile
import com.example.memory.PendingDisambiguation
import android.webkit.WebView
import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner
import com.example.accessibility.AccessibilityStatus
import com.example.accessibility.AgentAccessibilityService
import com.example.browser.WebAgentState
import com.example.comms.CallOrchestratorState
import com.example.comms.ClawNotificationListenerService
import com.example.comms.VoipConfig
import com.example.ota.OtaPermissionsSnapshot
import com.example.ota.OtaStatus
import com.example.security.AntiTheftState
import com.example.sensors.DeviceHealthSnapshot
import com.example.service.AgentForegroundService
import com.example.service.HeartbeatStatus
import com.example.skills.SkillPlaybook
import com.example.vision.CameraVisionState
import com.example.voice.VoiceEngineState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File

data class PermissionChecklistItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val isGranted: Boolean,
    val runtimePermission: String? = null,
    val specialIntentType: SpecialPermissionType? = null
)

enum class SpecialPermissionType {
    INSTALL_UNKNOWN_APPS,
    IGNORE_BATTERY_OPTIMIZATION,
    WRITE_SETTINGS,
    DND_ACCESS,
    ALL_FILES_ACCESS
}

class MainViewModel(
    private val context: Context,
    private val container: AppContainer
) : ViewModel() {

    val providers: StateFlow<List<AIProviderConfig>> = container.vaultManager.providers
    val profile: StateFlow<OwnerVaultProfile> = container.vaultManager.profile
    val dailyTokensUsed: StateFlow<Int> = container.vaultManager.dailyTokensUsed
    val lastActiveRoute: StateFlow<String> = container.aiRouterManager.lastActiveRoute
    val health: StateFlow<DeviceHealthSnapshot> = container.sensorHealthManager.health
    val memorySnapshot: StateFlow<MemoryFilesSnapshot> = container.memoryManager.snapshot
    val skills: StateFlow<List<SkillPlaybook>> = container.skillManager.skills
    val identityTiles: StateFlow<List<OwnerIdentityTile>> = container.ownerIdentityEngine.tiles
    val identityBusy: StateFlow<Boolean> = container.ownerIdentityEngine.isBusy
    val identityStatus: StateFlow<String> = container.ownerIdentityEngine.lastStatus
    val otaStatus: StateFlow<OtaStatus> = container.updateManager.status
    val crashes: StateFlow<List<CrashRecord>> = container.crashCatcher.crashes
    val voiceState: StateFlow<VoiceEngineState> = container.voiceEngine.state
    val accessibilityStatus: StateFlow<AccessibilityStatus> = AgentAccessibilityService.status
    val cameraState: StateFlow<CameraVisionState> = container.cameraVisionManager.state
    val webState: StateFlow<WebAgentState> = container.stealthWebViewManager.state
    val callState: StateFlow<CallOrchestratorState> = container.callOrchestrator.state
    val notifListenerConnected: StateFlow<Boolean> = ClawNotificationListenerService.isConnected
    val heartbeatStatus: StateFlow<HeartbeatStatus> = AgentForegroundService.status
    val antiTheftState: StateFlow<AntiTheftState> = container.remoteCommandService.state
    val localLlmState: StateFlow<LocalLlmState> = container.localLlmEngine.state

    val transcripts: StateFlow<List<TranscriptEntity>> = container.memoryManager.recentTranscripts
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activities: StateFlow<List<ActivityLogEntity>> = container.memoryManager.recentActivities
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private var activeCommandJob: Job? = null

    private val _isExecuting = MutableStateFlow(false)
    val isExecuting: StateFlow<Boolean> = _isExecuting.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    private val _pendingDisambiguation = MutableStateFlow<PendingDisambiguation?>(null)
    val pendingDisambiguation: StateFlow<PendingDisambiguation?> = _pendingDisambiguation.asStateFlow()

    private val _pendingActionPlan = MutableStateFlow<PendingActionPlan?>(null)
    val pendingActionPlan: StateFlow<PendingActionPlan?> = _pendingActionPlan.asStateFlow()

    private val _requestedTab = MutableStateFlow<String?>(null)
    val requestedTab: StateFlow<String?> = _requestedTab.asStateFlow()

    private val _mobileGuardPrompt = MutableStateFlow<Pair<String, String>?>(null)
    val mobileGuardPrompt: StateFlow<Pair<String, String>?> = _mobileGuardPrompt.asStateFlow()

    private val _networkStatus = MutableStateFlow(container.aiRouterManager.getNetworkStatus())
    val networkStatus: StateFlow<NetworkStatus> = _networkStatus.asStateFlow()

    private val _permissionChecklist = MutableStateFlow<List<PermissionChecklistItem>>(emptyList())
    val permissionChecklist: StateFlow<List<PermissionChecklistItem>> = _permissionChecklist.asStateFlow()

    private val _otaPermissions = MutableStateFlow(container.updateManager.getPermissionsSnapshot())
    val otaPermissions: StateFlow<OtaPermissionsSnapshot> = _otaPermissions.asStateFlow()

    private val _autoCheckOta = MutableStateFlow(container.vaultManager.isAutoCheckOtaEnabled())
    val autoCheckOta: StateFlow<Boolean> = _autoCheckOta.asStateFlow()

    private val _restrictedGuideAck = MutableStateFlow(container.vaultManager.isRestrictedSettingsAcknowledged())
    val restrictedGuideAck: StateFlow<Boolean> = _restrictedGuideAck.asStateFlow()

    private val _xosGuideAck = MutableStateFlow(container.vaultManager.isXosGuideAcknowledged())
    val xosGuideAck: StateFlow<Boolean> = _xosGuideAck.asStateFlow()

    init {
        refreshSystemAndPermissions()
        container.voiceEngine.setOnRecognizedCommandListener { spoken, isContinuousVoice ->
            handleSpokenCommand(spoken, isContinuousVoice)
        }
        if (container.vaultManager.isAutoCheckOtaEnabled() &&
            container.aiRouterManager.getNetworkStatus().isOnline &&
            container.updateManager.status.value is OtaStatus.Idle
        ) {
            viewModelScope.launch {
                container.updateManager.checkForUpdate()
            }
        }
    }

    fun startSensors() = container.sensorHealthManager.startMonitoring()
    fun stopSensors() = container.sensorHealthManager.stopMonitoring()

    fun refreshSystemAndPermissions() {
        container.sensorHealthManager.refreshSystemSnapshot()
        _networkStatus.value = container.aiRouterManager.getNetworkStatus()
        _permissionChecklist.value = buildChecklist()
        _otaPermissions.value = container.updateManager.getPermissionsSnapshot()
        container.localLlmEngine.refreshStorageAndPartialState()
        if (hasMicPermission() && container.vaultManager.isHandsFreeWakeEnabled() &&
            !AgentForegroundService.status.value.isRunning
        ) {
            runCatching { AgentForegroundService.start(context) }
        }
        container.voiceEngine.ensureWakeMonitorIfReady()
    }

    private fun buildChecklist(): List<PermissionChecklistItem> {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val batteryExempt = pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
        val dndGranted = nm?.isNotificationPolicyAccessGranted ?: false
        val allFilesGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
        val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            hasRuntime(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            true
        }
        val btConnectGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            hasRuntime(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            true
        }
        val activityRecGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            hasRuntime(Manifest.permission.ACTIVITY_RECOGNITION)
        } else {
            true
        }

        return listOf(
            PermissionChecklistItem(
                id = "notif",
                title = "Notifications (API 33+)",
                subtitle = "Required for 24/7 Heartbeat, OTA alerts, and Handover prompts",
                isGranted = notifGranted,
                runtimePermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Manifest.permission.POST_NOTIFICATIONS
                } else null
            ),
            PermissionChecklistItem(
                id = "contacts",
                title = "Contacts Read",
                subtitle = "Smart disambiguation & MEMORY.md relation learning",
                isGranted = hasRuntime(Manifest.permission.READ_CONTACTS),
                runtimePermission = Manifest.permission.READ_CONTACTS
            ),
            PermissionChecklistItem(
                id = "phone",
                title = "Phone Calls & State",
                subtitle = "Hands-free dialing & Smart Call Announcer (Phase 3)",
                isGranted = hasRuntime(Manifest.permission.CALL_PHONE) && hasRuntime(Manifest.permission.READ_PHONE_STATE),
                runtimePermission = Manifest.permission.CALL_PHONE
            ),
            PermissionChecklistItem(
                id = "audio",
                title = "Microphone & Bluetooth Audio",
                subtitle = "3-Layer AI ENC voice engine & neckband SCO (Phase 2)",
                isGranted = hasRuntime(Manifest.permission.RECORD_AUDIO) && btConnectGranted,
                runtimePermission = Manifest.permission.RECORD_AUDIO
            ),
            PermissionChecklistItem(
                id = "camera",
                title = "Camera & Activity Recognition",
                subtitle = "Face unlock fail-safe, Vision Eye, and motion guard",
                isGranted = hasRuntime(Manifest.permission.CAMERA) && activityRecGranted,
                runtimePermission = Manifest.permission.CAMERA
            ),
            PermissionChecklistItem(
                id = "battery",
                title = "Ignore Battery Optimizations",
                subtitle = "Prevents Infinix XOS from killing ClawOS background services",
                isGranted = batteryExempt,
                specialIntentType = SpecialPermissionType.IGNORE_BATTERY_OPTIMIZATION
            ),
            PermissionChecklistItem(
                id = "ota_install",
                title = "Install Unknown Apps (OTA)",
                subtitle = "Enables 1-tap in-place APK updates from GitHub Releases",
                isGranted = container.updateManager.canRequestPackageInstalls(),
                specialIntentType = SpecialPermissionType.INSTALL_UNKNOWN_APPS
            ),
            PermissionChecklistItem(
                id = "write_settings",
                title = "Modify System Settings",
                subtitle = "Allows OLED Idle Black Screen brightness control (1–5%)",
                isGranted = Settings.System.canWrite(context),
                specialIntentType = SpecialPermissionType.WRITE_SETTINGS
            ),
            PermissionChecklistItem(
                id = "dnd",
                title = "Do Not Disturb Policy Access",
                subtitle = "Mutes ringtone immediately during Smart Call Announcement",
                isGranted = dndGranted,
                specialIntentType = SpecialPermissionType.DND_ACCESS
            ),
            PermissionChecklistItem(
                id = "storage",
                title = "All Files Access (MANAGE_EXTERNAL_STORAGE)",
                subtitle = "Reads CapCut, AutoCAD, DCIM, and Downloads folders",
                isGranted = allFilesGranted,
                specialIntentType = SpecialPermissionType.ALL_FILES_ACCESS
            )
        )
    }

    private fun hasRuntime(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    fun hasMicPermission(): Boolean = hasRuntime(Manifest.permission.RECORD_AUDIO)
    fun hasCameraPermission(): Boolean = hasRuntime(Manifest.permission.CAMERA)

    fun sendCommand(text: String, requireVision: Boolean = false, bypassMobileGuard: Boolean = false) {
        if (text.isBlank() || _isExecuting.value) return
        activeCommandJob = viewModelScope.launch {
            _isExecuting.value = true
            _statusBanner.value = null
            _networkStatus.value = container.aiRouterManager.getNetworkStatus()
            try {
                when (val result = container.aiRouterManager.processOwnerCommand(
                    rawInput = text,
                    requireVision = requireVision,
                    bypassMobileDataGuardOnce = bypassMobileGuard
                )) {
                    is AgentExecutionResult.Success -> {
                        _mobileGuardPrompt.value = null
                        if (!result.navigateToTab.isNullOrBlank()) {
                            _requestedTab.value = result.navigateToTab
                        }
                    }
                    is AgentExecutionResult.NeedsDisambiguation -> {
                        _pendingDisambiguation.value = result.disambiguation
                        _statusBanner.value = result.promptMessage
                    }
                    is AgentExecutionResult.NeedsActionConfirmation -> {
                        _pendingActionPlan.value = result.plan
                        _statusBanner.value = result.promptMessage
                    }
                    is AgentExecutionResult.BlockedByGuard -> {
                        if (result.canOverrideOnce) {
                            _mobileGuardPrompt.value = text to result.reason
                        } else {
                            _statusBanner.value = result.reason
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.localizedMessage ?: "Command execution failed."
                _statusBanner.value = msg
                runCatching { container.memoryManager.recordTurn("assistant", msg, "System Error", 0) }
            } finally {
                _isExecuting.value = false
                activeCommandJob = null
            }
        }
    }

    fun cancelCommand() {
        activeCommandJob?.cancel()
        activeCommandJob = null
        _isExecuting.value = false
        _statusBanner.value = "Command cancelled."
    }

    fun confirmDisambiguation(candidate: ContactMatch, permanentRelationLabel: String?) {
        val pending = _pendingDisambiguation.value ?: return
        viewModelScope.launch {
            _isExecuting.value = true
            try {
                val res = container.aiRouterManager.resolveDisambiguationSelection(
                    pending = pending,
                    chosen = candidate,
                    saveRelationLabel = permanentRelationLabel
                )
                if (res is AgentExecutionResult.Success) {
                    _statusBanner.value = res.replyText
                }
            } finally {
                _pendingDisambiguation.value = null
                _isExecuting.value = false
            }
        }
    }

    fun dismissDisambiguation() {
        _pendingDisambiguation.value = null
    }

    fun confirmPendingActionPlan(speakResult: Boolean = false) {
        val plan = _pendingActionPlan.value ?: return
        _pendingActionPlan.value = null
        viewModelScope.launch {
            _isExecuting.value = true
            try {
                val res = container.aiRouterManager.executeConfirmedActionPlan(plan)
                if (res is AgentExecutionResult.Success) {
                    _statusBanner.value = res.replyText
                    if (speakResult) {
                        container.voiceEngine.speak(res.replyText.take(220), autoListenAfterSpeak = true)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _statusBanner.value = e.localizedMessage ?: "Action plan execution failed."
            } finally {
                _isExecuting.value = false
            }
        }
    }

    fun dismissPendingActionPlan() {
        _pendingActionPlan.value = null
    }

    fun consumeRequestedTab() {
        _requestedTab.value = null
    }

    fun dismissMobileGuardPrompt() {
        _mobileGuardPrompt.value = null
    }

    fun clearStatusBanner() {
        _statusBanner.value = null
    }

    fun saveMarkdown(fileName: String, content: String) {
        viewModelScope.launch {
            container.memoryManager.saveMarkdownFile(fileName, content)
            _statusBanner.value = "Saved $fileName"
        }
    }

    fun forceCompactHistory() {
        viewModelScope.launch {
            val msg = container.memoryManager.forceCompactHistory()
            _statusBanner.value = msg
        }
    }

    fun saveSkill(id: String, markdown: String) {
        viewModelScope.launch {
            container.skillManager.saveSkill(id, markdown)
            _statusBanner.value = "Saved SKILL.md for $id"
        }
    }

    fun getApiKey(providerId: String): String = container.vaultManager.getApiKey(providerId)
    fun getLocalModelCatalog(): List<LocalLlmModelSpec> = container.localLlmEngine.getModelCatalog()
    fun downloadLocalModel(spec: LocalLlmModelSpec) = container.localLlmEngine.downloadModel(spec)
    fun cancelLocalModelDownload() = container.localLlmEngine.cancelDownload()
    fun clearPartialLocalDownloads() = container.localLlmEngine.clearPartialDownloads()
    fun importLocalModel(uri: Uri) = container.localLlmEngine.importModelFromUri(uri)
    fun reloadLocalModel() = container.localLlmEngine.loadSavedOrDetectedModel()
    fun unloadLocalModel(deleteFile: Boolean) = container.localLlmEngine.unloadModel(deleteFile)
    fun getHuggingFaceToken(): String = container.vaultManager.getHuggingFaceToken()
    fun saveHuggingFaceToken(token: String) {
        container.vaultManager.setHuggingFaceToken(token)
        _statusBanner.value = if (token.isBlank()) "Cleared HuggingFace token." else "Saved HuggingFace token securely."
    }

    fun upsertProvider(config: AIProviderConfig, apiKey: String?) {
        container.vaultManager.upsertProvider(config, apiKey)
        _statusBanner.value = "Saved ${config.name}"
    }

    fun addCustomProvider(
        name: String,
        baseUrl: String,
        modelName: String,
        tier: ProviderTier,
        apiKey: String
    ) {
        val cleanId = "custom_${System.currentTimeMillis()}"
        val cfg = AIProviderConfig(
            id = cleanId,
            name = name.ifBlank { "Custom Endpoint" },
            baseUrl = baseUrl.trim(),
            modelName = modelName.trim(),
            tier = tier,
            protocol = ProviderProtocol.OPENAI_COMPAT,
            enabled = true,
            priority = if (tier == ProviderTier.FREE) 8 else 30,
            isCustom = true
        )
        container.vaultManager.upsertProvider(cfg, apiKey)
        _statusBanner.value = "Added custom provider ${cfg.name}"
    }

    fun deleteCustomProvider(providerId: String) {
        container.vaultManager.deleteCustomProvider(providerId)
    }

    fun updateProfile(newProfile: OwnerVaultProfile, githubToken: String? = null) {
        container.vaultManager.updateProfile(newProfile)
        if (githubToken != null) {
            container.vaultManager.setGithubToken(githubToken)
        }
        _statusBanner.value = "Vault profile updated."
    }

    fun getGithubToken(): String = container.vaultManager.getGithubToken()

    fun setRestrictedGuideAcknowledged(ack: Boolean) {
        container.vaultManager.setRestrictedSettingsAcknowledged(ack)
        _restrictedGuideAck.value = ack
    }

    fun setXosGuideAcknowledged(ack: Boolean) {
        container.vaultManager.setXosGuideAcknowledged(ack)
        _xosGuideAck.value = ack
    }

    fun toggleAutoCheckOta(enabled: Boolean) {
        container.vaultManager.setAutoCheckOtaEnabled(enabled)
        _autoCheckOta.value = enabled
    }

    fun checkOtaUpdate() {
        viewModelScope.launch {
            container.updateManager.checkForUpdate()
        }
    }

    fun downloadOtaUpdate(update: OtaStatus.UpdateAvailable) {
        viewModelScope.launch {
            container.updateManager.downloadUpdate(update)
        }
    }

    fun installOtaUpdate(ready: OtaStatus.ReadyToInstall) {
        tryInstallOtaApk(ready.apkFile, ready.remoteVersion)
    }

    fun tryInstallOtaApk(apkFile: File, remoteVersion: String = "") {
        container.updateManager.launchInPlaceInstaller(apkFile, remoteVersion)
            .onFailure { _statusBanner.value = it.message }
    }

    fun tryInstallOtaFallbackViewer(apkFile: File) {
        container.updateManager.launchSystemPackageViewer(apkFile)
            .onFailure { _statusBanner.value = it.message }
    }

    fun saveOtaApkToDownloads(apkFile: File, remoteVersion: String) {
        viewModelScope.launch {
            container.updateManager.saveApkToPublicDownloads(apkFile, remoteVersion)
                .onSuccess { savedPath ->
                    _statusBanner.value = "Saved APK to $savedPath. You can now uninstall old ClawOS (if needed) and tap the APK in Files/Downloads to install."
                }
                .onFailure { err ->
                    _statusBanner.value = "Could not save to Downloads: ${err.message}"
                }
        }
    }

    fun deactivateAdminAndUninstallOldApp() {
        container.deviceAdminController.deactivateAdmin()
        refreshAntiTheftState()
        _otaPermissions.value = container.updateManager.getPermissionsSnapshot()
        val launched = runCatching {
            context.startActivity(container.updateManager.buildUninstallSelfIntent())
        }.isSuccess
        if (!launched) {
            runCatching { context.startActivity(container.updateManager.buildAppDetailsIntent()) }
        }
    }

    fun disableDeviceAdmin() {
        val removed = container.deviceAdminController.deactivateAdmin()
        refreshAntiTheftState()
        _otaPermissions.value = container.updateManager.getPermissionsSnapshot()
        _statusBanner.value = if (removed) {
            "Device Admin deactivated. ClawOS can now be uninstalled cleanly if needed."
        } else {
            "Device Admin is already inactive."
        }
    }

    fun exportBackup(uri: Uri, passphrase: String) {
        viewModelScope.launch {
            container.vaultManager.exportEncryptedBackup(uri, passphrase)
                .onSuccess { bytes -> _statusBanner.value = "Encrypted backup exported ($bytes bytes)." }
                .onFailure { err -> _statusBanner.value = "Backup export failed: ${err.message}" }
        }
    }

    fun importBackup(uri: Uri, passphrase: String) {
        viewModelScope.launch {
            container.vaultManager.importEncryptedBackup(uri, passphrase)
                .onSuccess { files ->
                    container.memoryManager.refreshSnapshotSync()
                    container.skillManager.reloadSkills()
                    _statusBanner.value = "Restored $files encrypted items from backup."
                }
                .onFailure { err -> _statusBanner.value = "Backup restore failed: ${err.message}" }
        }
    }

    fun getLatestCrashText(): String = container.crashCatcher.getLatestCrashReportText()
    fun clearCrashes() = container.crashCatcher.clearAllCrashes()

    // Phase 2 & 3 Organ Actions
    private fun handleSpokenCommand(spoken: String, isContinuousVoice: Boolean) {
        val lower = spoken.lowercase().trim()
        val activeCall = container.callOrchestrator.state.value.activeIncomingCall
        if (activeCall != null) {
            when {
                lower == "yes" || lower.contains("receive") || spoken.contains("ANSWER_CALL") || spoken.contains("রিসিভ") -> {
                    container.callOrchestrator.answerActiveCall()
                    return
                }
                lower == "no" || lower.contains("busy") || spoken.contains("DECLINE_BUSY") || spoken.contains("ব্যস্ত") -> {
                    container.callOrchestrator.declineAndAutoReplyBusy()
                    return
                }
            }
        }

        if (_pendingActionPlan.value != null) {
            when {
                lower in listOf("yes", "ok", "okay", "sure", "confirm", "execute", "go ahead", "do it") ||
                    spoken.contains("হ্যাঁ") || spoken.contains("ঠিক আছে") || spoken.contains("করো") ||
                    spoken.contains("করুন") || spoken.contains("চালাও") || spoken.contains("দাও") -> {
                    confirmPendingActionPlan(speakResult = isContinuousVoice)
                    return
                }
                lower in listOf("no", "cancel", "stop", "skip", "abort") ||
                    spoken.contains("না") || spoken.contains("বাতিল") || spoken.contains("থাক") -> {
                    dismissPendingActionPlan()
                    container.voiceEngine.speak("ঠিক আছে বস, বাতিল করলাম।", autoListenAfterSpeak = isContinuousVoice)
                    return
                }
            }
        }

        when {
            lower == "done" || lower.contains("baki") || spoken.contains("DONE") -> {
                container.stealthWebViewManager.resumeAfterHumanHandover()
                container.voiceEngine.speak("Resuming your browser task now.", autoListenAfterSpeak = isContinuousVoice)
            }
            lower.contains("take my selfie") -> {
                container.cameraVisionManager.takeHandsFreeSelfieWithCountdown()
            }
            lower.contains("pocket lock") -> {
                AgentAccessibilityService.instance?.enablePocketTouchLock(idleOledDim = false)
            }
            else -> {
                activeCommandJob = viewModelScope.launch {
                    _isExecuting.value = true
                    try {
                        when (val res = container.aiRouterManager.processOwnerCommand(spoken)) {
                            is AgentExecutionResult.Success -> {
                                if (!res.navigateToTab.isNullOrBlank()) {
                                    _requestedTab.value = res.navigateToTab
                                }
                                container.voiceEngine.speak(
                                    res.replyText.take(280),
                                    autoListenAfterSpeak = isContinuousVoice
                                )
                            }
                            is AgentExecutionResult.NeedsDisambiguation -> {
                                _pendingDisambiguation.value = res.disambiguation
                                container.voiceEngine.speak(res.promptMessage, autoListenAfterSpeak = false)
                            }
                            is AgentExecutionResult.NeedsActionConfirmation -> {
                                _pendingActionPlan.value = res.plan
                                _statusBanner.value = res.promptMessage
                                container.voiceEngine.speak(
                                    res.promptMessage.take(260),
                                    autoListenAfterSpeak = true
                                )
                            }
                            is AgentExecutionResult.BlockedByGuard -> {
                                _statusBanner.value = res.reason
                                container.voiceEngine.speak(res.reason.take(180), autoListenAfterSpeak = false)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val msg = e.localizedMessage ?: "Voice command error."
                        _statusBanner.value = msg
                        runCatching { container.memoryManager.recordTurn("assistant", msg, "Voice Error", 0) }
                    } finally {
                        _isExecuting.value = false
                        activeCommandJob = null
                    }
                }
            }
        }
    }

    fun enrollVoice(env: String) = container.voiceEngine.enrollOwnerVoiceSample(env)
    fun verifyVoice() = container.voiceEngine.verifyOwnerVoiceGate()
    fun clearVoiceprints() = container.voiceEngine.clearVoiceprints()
    fun removeVoiceprintPart(partId: String) = container.voiceEngine.removeVoiceprintPart(partId)
    fun toggleVoiceLock(enabled: Boolean) = container.voiceEngine.setVoiceLockEnabled(enabled)
    fun toggleHandsFreeWake(enabled: Boolean) {
        container.voiceEngine.setHandsFreeWakeEnabled(enabled)
        if (enabled && hasMicPermission() && !AgentForegroundService.status.value.isRunning) {
            runCatching { AgentForegroundService.start(context) }
        }
    }
    fun toggleSilentAlwaysOn(enabled: Boolean) = container.voiceEngine.setSilentAlwaysOn(enabled)
    fun toggleContinuousVoiceChat(enabled: Boolean) = container.voiceEngine.setContinuousConversationEnabled(enabled)
    fun startListening(lang: String) = container.voiceEngine.startHandsFreeListening(lang, fromWakeMonitor = false, skipWakeWordCheck = true)
    fun stopVoice() = container.voiceEngine.interruptAllVoice()
    fun connectGeminiLive() = container.voiceEngine.connectGeminiLiveSession()
    fun disconnectGeminiLive() = container.voiceEngine.disconnectGeminiLiveSession()

    fun enablePocketLock(idleOledDim: Boolean) {
        AgentAccessibilityService.instance?.enablePocketTouchLock(idleOledDim)
    }
    fun dismissPopups() {
        AgentAccessibilityService.instance?.dismissPopupsHumanLike()
    }
    fun inspectUiTree(): String {
        return AgentAccessibilityService.instance?.inspectCurrentUiTreeSummary()
            ?: "Accessibility service not enabled."
    }
    fun clickElement(label: String) {
        AgentAccessibilityService.instance?.clickElementWithSelfHealing(label)
    }
    fun openPlayStoreApp(query: String) {
        AgentAccessibilityService.instance?.openPlayStoreAppInstaller(query)
    }

    fun bindCamera(owner: LifecycleOwner, previewView: PreviewView, useFront: Boolean) {
        container.cameraVisionManager.bindCamera(owner, previewView, useFront)
    }
    fun enrollFace() = container.cameraVisionManager.enrollOwnerFace()
    fun enrollFaceFromPhoto(uri: Uri) = container.cameraVisionManager.enrollOwnerFaceFromPhotoUri(uri)
    fun verifyFaceFromPhoto(uri: Uri) = container.cameraVisionManager.verifyOwnerFaceFromPhotoUri(uri)
    fun clearEnrolledFaces() = container.cameraVisionManager.clearFaceEmbeddings()
    fun verifyFaceUnlock() {
        container.cameraVisionManager.verifyOwnerFace {
            AgentAccessibilityService.instance?.disablePocketLockAndIdleScreen()
        }
    }
    fun takeSelfieCountdown() = container.cameraVisionManager.takeHandsFreeSelfieWithCountdown()
    fun analyzeVideoUri(uri: Uri) = container.cameraVisionManager.analyzeVideoForSocialMetadata(uri)
    fun trimVideoUri(uri: Uri) = container.cameraVisionManager.trimClipWithMedia3(uri)

    fun importVoiceAudioFile(uri: Uri) = container.voiceEngine.importAudioVoiceprintFromUri(uri)
    fun importVoiceAudioFiles(uris: List<Uri>) = container.voiceEngine.importAudioVoiceprintsFromUris(uris)

    fun importPersonalFileTile(uri: Uri, customTitle: String? = null) {
        viewModelScope.launch {
            container.ownerIdentityEngine.importFileOrImageTile(uri, customTitle)
                .onSuccess { msg -> _statusBanner.value = msg }
                .onFailure { err -> _statusBanner.value = "Import failed: ${err.message}" }
        }
    }

    fun addManualIdentityTile(title: String, category: String, detailText: String) {
        viewModelScope.launch {
            container.ownerIdentityEngine.addManualDetailTile(title, category, detailText)
                .onSuccess { msg -> _statusBanner.value = msg }
                .onFailure { err -> _statusBanner.value = "Failed: ${err.message}" }
        }
    }

    fun deleteIdentityTile(tileId: String) {
        container.ownerIdentityEngine.deleteTile(tileId)
    }

    fun scanPhoneIntoMemory() {
        viewModelScope.launch {
            container.ownerIdentityEngine.scanDeviceIntoMemory()
                .onSuccess { msg -> _statusBanner.value = msg }
                .onFailure { err -> _statusBanner.value = "Phone scan failed: ${err.message}" }
        }
    }

    fun configureWebView(webView: WebView) = container.stealthWebViewManager.configureWebView(webView)
    fun loadWebUrl(url: String) = container.stealthWebViewManager.loadUrl(url)
    fun extractDom() = container.stealthWebViewManager.extractDomSnapshot()
    fun autofillShipping() = container.stealthWebViewManager.autofillShippingFromVault()
    fun injectOtp(otp: String) = container.stealthWebViewManager.onIncomingOtpReceived(otp)
    fun resumeWebHandover() = container.stealthWebViewManager.resumeAfterHumanHandover()

    // Phase 3 Guard & Call Actions
    fun answerIncomingCall() = container.callOrchestrator.answerActiveCall()
    fun declineBusyCall() = container.callOrchestrator.declineAndAutoReplyBusy()
    fun toggleClir(enabled: Boolean) = container.callOrchestrator.setClirPrivateEnabled(enabled)
    fun dialPrivate(num: String) = container.callOrchestrator.dialWithOptionalClir(num)
    fun dialVoip(dest: String) = container.callOrchestrator.initiateVoipOrTwilioCall(dest)
    fun loadVoipConfig(): VoipConfig = container.callOrchestrator.loadVoipConfig()
    fun saveVoipConfig(cfg: VoipConfig) = container.callOrchestrator.saveVoipConfig(cfg)
    fun generateWebRtcLink(): String = container.callOrchestrator.generateOneTimeWebRtcCallLink()

    fun startHeartbeatService() = AgentForegroundService.start(context)
    fun stopHeartbeatService() = AgentForegroundService.stop(context)
    fun runBriefingNow() {
        val intent = android.content.Intent(context, AgentForegroundService::class.java)
            .setAction(AgentForegroundService.ACTION_RUN_BRIEFING)
        context.startForegroundService(intent)
    }

    fun getHmacSecret(): String = container.vaultManager.getOrCreateHmacSecret()
    fun getRemoteRelayUrl(): String = container.vaultManager.getRemoteRelayUrl()
    fun getDeadManHours(): Int = container.vaultManager.getDeadManHours()
    fun refreshAntiTheftState() = container.remoteCommandService.refreshState()
    fun toggleAntiTheftArmed(armed: Boolean) = container.remoteCommandService.setArmed(armed)
    fun toggleQuickSettingsGuard(enabled: Boolean) = container.remoteCommandService.setQuickSettingsGuard(enabled)
    fun captureSimBaseline() {
        container.remoteCommandService.captureSimBaseline()
    }
    fun checkSimTamper() {
        container.remoteCommandService.checkSimTampering()
    }
    fun ownerCheckIn() = container.remoteCommandService.recordOwnerCheckIn()
    fun updateRelayAndDeadMan(url: String, hours: Int) {
        container.vaultManager.setRemoteRelayUrl(url)
        container.vaultManager.setDeadManHours(hours)
        _statusBanner.value = "Updated Relay & Dead-Man Switch ($hours h)."
    }
    fun createSignedCommandJson(cmd: String): String = container.remoteCommandService.createSignedCommandJson(cmd)
    fun testSignedCommand(json: String) {
        viewModelScope.launch {
            container.remoteCommandService.verifyAndExecuteSignedCommand(json)
        }
    }

    class Factory(
        private val context: Context,
        private val container: AppContainer
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return MainViewModel(context.applicationContext, container) as T
        }
    }
}
