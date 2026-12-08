package com.example

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.HealthAndSafety
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ai.configureAppCheck
import com.example.ui.MainViewModel
import com.example.ui.SpecialPermissionType
import com.example.ui.screens.CommandHubScreen
import com.example.ui.screens.GuardCallsScreen
import com.example.ui.screens.MemorySkillsScreen
import com.example.ui.screens.OnboardingHealthScreen
import com.example.ui.screens.OrgansScreen
import com.example.ui.screens.SettingsProvidersScreen
import com.example.ui.screens.SmartBrowserScreen
import com.example.ui.theme.ClawOSTheme

private enum class ClawTab(
    val route: String,
    val labelRes: Int,
    val icon: ImageVector
) {
    COMMAND("command", R.string.tab_command, Icons.Default.Bolt),
    ORGANS("organs", R.string.tab_organs, Icons.Default.Visibility),
    BROWSER("browser", R.string.tab_browser, Icons.Default.Public),
    GUARD("guard", R.string.tab_guard, Icons.Default.Security),
    HEALTH("health", R.string.tab_onboarding, Icons.Default.HealthAndSafety),
    MEMORY("memory", R.string.tab_memory, Icons.Default.Memory),
    SETTINGS("settings", R.string.tab_settings, Icons.Default.Settings)
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureAppCheck(this, intent)
        enableEdgeToEdge()
        val app = application as ClawOSApplication
        setContent {
            ClawOSTheme {
                val vm: MainViewModel = viewModel(
                    factory = MainViewModel.Factory(applicationContext, app.container)
                )
                ClawOSRoot(vm = vm, container = app.container)
            }
        }
    }
}

@Composable
private fun ClawOSRoot(
    vm: MainViewModel,
    container: AppContainer
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var activeTab by remember { mutableStateOf(ClawTab.COMMAND) }
    var pendingBackupPassphrase by remember { mutableStateOf("") }
    var pendingDocTileTitle by remember { mutableStateOf<String?>(null) }
    var videoPickForTrim by remember { mutableStateOf(false) }
    var pendingPermissionCallback by remember { mutableStateOf<(() -> Unit)?>(null) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    vm.startSensors()
                    vm.refreshSystemAndPermissions()
                    vm.refreshAntiTheftState()
                }
                Lifecycle.Event.ON_PAUSE -> vm.stopSensors()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val runtimePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        vm.refreshSystemAndPermissions()
        val cb = pendingPermissionCallback
        pendingPermissionCallback = null
        if (granted) cb?.invoke()
    }

    val runWithMicPermission: (() -> Unit) -> Unit = { action ->
        if (vm.hasMicPermission()) {
            action()
        } else {
            pendingPermissionCallback = action
            runtimePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    val specialSettingsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        vm.refreshSystemAndPermissions()
        vm.refreshAntiTheftState()
    }

    val exportBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null && pendingBackupPassphrase.length >= 4) {
            vm.exportBackup(uri, pendingBackupPassphrase)
        }
    }

    val importBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null && pendingBackupPassphrase.length >= 4) {
            vm.importBackup(uri, pendingBackupPassphrase)
        }
    }

    val videoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            if (videoPickForTrim) vm.trimVideoUri(uri) else vm.analyzeVideoUri(uri)
        }
    }

    val voiceAudioPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) vm.importVoiceAudioFiles(uris)
    }

    val faceEnrollPhotoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) vm.enrollFaceFromPhoto(uri)
    }

    val faceVerifyPhotoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) vm.verifyFaceFromPhoto(uri)
    }

    val personalDocPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            vm.importPersonalFileTile(uri, pendingDocTileTitle)
            pendingDocTileTitle = null
        }
    }

    val localModelPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) vm.importLocalModel(uri)
    }

    val providers by vm.providers.collectAsStateWithLifecycle()
    val profile by vm.profile.collectAsStateWithLifecycle()
    val dailyTokensUsed by vm.dailyTokensUsed.collectAsStateWithLifecycle()
    val lastActiveRoute by vm.lastActiveRoute.collectAsStateWithLifecycle()
    val networkStatus by vm.networkStatus.collectAsStateWithLifecycle()
    val health by vm.health.collectAsStateWithLifecycle()
    val transcripts by vm.transcripts.collectAsStateWithLifecycle()
    val isExecuting by vm.isExecuting.collectAsStateWithLifecycle()
    val statusBanner by vm.statusBanner.collectAsStateWithLifecycle()
    val pendingDisambiguation by vm.pendingDisambiguation.collectAsStateWithLifecycle()
    val pendingActionPlan by vm.pendingActionPlan.collectAsStateWithLifecycle()
    val requestedTab by vm.requestedTab.collectAsStateWithLifecycle()
    val mobileGuardPrompt by vm.mobileGuardPrompt.collectAsStateWithLifecycle()
    val checklist by vm.permissionChecklist.collectAsStateWithLifecycle()
    val restrictedAck by vm.restrictedGuideAck.collectAsStateWithLifecycle()
    val xosAck by vm.xosGuideAck.collectAsStateWithLifecycle()
    val memorySnapshot by vm.memorySnapshot.collectAsStateWithLifecycle()
    val skills by vm.skills.collectAsStateWithLifecycle()
    val identityTiles by vm.identityTiles.collectAsStateWithLifecycle()
    val identityBusy by vm.identityBusy.collectAsStateWithLifecycle()
    val identityStatus by vm.identityStatus.collectAsStateWithLifecycle()
    val otaStatus by vm.otaStatus.collectAsStateWithLifecycle()
    val otaPermissions by vm.otaPermissions.collectAsStateWithLifecycle()
    val autoCheckOta by vm.autoCheckOta.collectAsStateWithLifecycle()
    val crashes by vm.crashes.collectAsStateWithLifecycle()
    val voiceState by vm.voiceState.collectAsStateWithLifecycle()
    val accessibilityStatus by vm.accessibilityStatus.collectAsStateWithLifecycle()
    val cameraState by vm.cameraState.collectAsStateWithLifecycle()
    val webState by vm.webState.collectAsStateWithLifecycle()
    val callState by vm.callState.collectAsStateWithLifecycle()
    val notifListenerConnected by vm.notifListenerConnected.collectAsStateWithLifecycle()
    val heartbeatStatus by vm.heartbeatStatus.collectAsStateWithLifecycle()
    val antiTheftState by vm.antiTheftState.collectAsStateWithLifecycle()
    val localLlmState by vm.localLlmState.collectAsStateWithLifecycle()

    LaunchedEffect(requestedTab) {
        val target = requestedTab ?: return@LaunchedEffect
        val mapped = when (target.uppercase()) {
            "COMMAND" -> ClawTab.COMMAND
            "ORGANS" -> ClawTab.ORGANS
            "BROWSER" -> ClawTab.BROWSER
            "GUARD" -> ClawTab.GUARD
            "HEALTH" -> ClawTab.HEALTH
            "MEMORY" -> ClawTab.MEMORY
            "SETTINGS" -> ClawTab.SETTINGS
            else -> null
        }
        if (mapped != null) activeTab = mapped
        vm.consumeRequestedTab()
    }

    val launchSpecialPermission: (SpecialPermissionType) -> Unit = { type ->
        val intent = when (type) {
            SpecialPermissionType.INSTALL_UNKNOWN_APPS -> container.updateManager.buildInstallUnknownAppsIntent()
            SpecialPermissionType.IGNORE_BATTERY_OPTIMIZATION -> Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${context.packageName}")
            )
            SpecialPermissionType.WRITE_SETTINGS -> Intent(
                Settings.ACTION_MANAGE_WRITE_SETTINGS,
                Uri.parse("package:${context.packageName}")
            )
            SpecialPermissionType.DND_ACCESS -> Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            SpecialPermissionType.ALL_FILES_ACCESS -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                )
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            }
        }
        runCatching { specialSettingsLauncher.launch(intent) }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            bottomBar = {
                if (!useRail) {
                    NavigationBar(windowInsets = WindowInsets.navigationBars) {
                        ClawTab.entries.forEach { tab ->
                            val label = stringResource(tab.labelRes)
                            NavigationBarItem(
                                selected = activeTab == tab,
                                onClick = { activeTab = tab },
                                alwaysShowLabel = false,
                                icon = { Icon(tab.icon, contentDescription = label) },
                                label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                modifier = Modifier.testTag("nav_${tab.route}")
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail {
                        ClawTab.entries.forEach { tab ->
                            val label = stringResource(tab.labelRes)
                            NavigationRailItem(
                                selected = activeTab == tab,
                                onClick = { activeTab = tab },
                                icon = { Icon(tab.icon, contentDescription = label) },
                                label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                modifier = Modifier.testTag("nav_${tab.route}")
                            )
                        }
                    }
                }

                when (activeTab) {
                    ClawTab.COMMAND -> CommandHubScreen(
                        profile = profile,
                        dailyTokensUsed = dailyTokensUsed,
                        lastActiveRoute = lastActiveRoute,
                        networkStatus = networkStatus,
                        health = health,
                        voiceState = voiceState,
                        transcripts = transcripts,
                        isExecuting = isExecuting,
                        statusBanner = statusBanner,
                        pendingDisambiguation = pendingDisambiguation,
                        pendingActionPlan = pendingActionPlan,
                        mobileGuardPrompt = mobileGuardPrompt,
                        hasAnyApiKey = container.vaultManager.hasAnyConfiguredApiKey(),
                        localLlmState = localLlmState,
                        onSendCommand = { text, bypass -> vm.sendCommand(text, bypassMobileGuard = bypass) },
                        onCancelCommand = vm::cancelCommand,
                        onStartVoiceInput = { runWithMicPermission { vm.startListening("bn-BD") } },
                        onToggleContinuousVoice = vm::toggleContinuousVoiceChat,
                        onQuickEnrollVoice = { runWithMicPermission { vm.enrollVoice("CommandHub") } },
                        onConfirmActionPlan = { vm.confirmPendingActionPlan(speakResult = false) },
                        onDismissActionPlan = vm::dismissPendingActionPlan,
                        onConfirmDisambiguation = vm::confirmDisambiguation,
                        onDismissDisambiguation = vm::dismissDisambiguation,
                        onDismissMobileGuard = vm::dismissMobileGuardPrompt,
                        onClearBanner = vm::clearStatusBanner,
                        onNavigateToSettings = { activeTab = ClawTab.SETTINGS }
                    )
                    ClawTab.ORGANS -> OrgansScreen(
                        voiceState = voiceState,
                        accessibilityStatus = accessibilityStatus,
                        cameraState = cameraState,
                        health = health,
                        onEnrollVoice = { env -> runWithMicPermission { vm.enrollVoice(env) } },
                        onPickVoiceAudioFile = { voiceAudioPicker.launch(arrayOf("audio/*")) },
                        onVerifyVoice = { runWithMicPermission { vm.verifyVoice() } },
                        onClearVoiceprints = vm::clearVoiceprints,
                        onRemoveVoiceprintPart = vm::removeVoiceprintPart,
                        onToggleVoiceLock = vm::toggleVoiceLock,
                        onToggleHandsFreeWake = vm::toggleHandsFreeWake,
                        onToggleSilentAlwaysOn = vm::toggleSilentAlwaysOn,
                        onToggleContinuousVoice = vm::toggleContinuousVoiceChat,
                        onStartListening = { lang -> runWithMicPermission { vm.startListening(lang) } },
                        onStopVoice = vm::stopVoice,
                        onConnectGeminiLive = vm::connectGeminiLive,
                        onDisconnectGeminiLive = vm::disconnectGeminiLive,
                        onEnablePocketLock = vm::enablePocketLock,
                        onDismissPopups = vm::dismissPopups,
                        onInspectUiTree = vm::inspectUiTree,
                        onClickElement = vm::clickElement,
                        onOpenPlayStoreApp = vm::openPlayStoreApp,
                        onBindCamera = vm::bindCamera,
                        onOpenCameraRequested = {
                            if (vm.hasCameraPermission()) {
                                true
                            } else {
                                runtimePermissionLauncher.launch(Manifest.permission.CAMERA)
                                false
                            }
                        },
                        onEnrollFace = vm::enrollFace,
                        onPickFaceEnrollPhoto = {
                            faceEnrollPhotoPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        },
                        onPickFaceVerifyPhoto = {
                            faceVerifyPhotoPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        },
                        onClearFaces = vm::clearEnrolledFaces,
                        onVerifyFaceUnlock = vm::verifyFaceUnlock,
                        onTakeSelfieCountdown = vm::takeSelfieCountdown,
                        onPickVideoAnalyze = {
                            videoPickForTrim = false
                            videoPickerLauncher.launch("video/*")
                        },
                        onPickVideoTrimMedia3 = {
                            videoPickForTrim = true
                            videoPickerLauncher.launch("video/*")
                        }
                    )
                    ClawTab.BROWSER -> SmartBrowserScreen(
                        webState = webState,
                        onConfigureWebView = vm::configureWebView,
                        onLoadUrl = vm::loadWebUrl,
                        onExtractDom = vm::extractDom,
                        onAutofillShipping = vm::autofillShipping,
                        onInjectOtp = vm::injectOtp,
                        onResumeHandover = vm::resumeWebHandover
                    )
                    ClawTab.GUARD -> GuardCallsScreen(
                        callState = callState,
                        voipConfig = vm.loadVoipConfig(),
                        notifListenerConnected = notifListenerConnected,
                        heartbeatStatus = heartbeatStatus,
                        antiTheftState = antiTheftState,
                        hmacSecret = vm.getHmacSecret(),
                        remoteRelayUrlInitial = vm.getRemoteRelayUrl(),
                        deadManHoursInitial = vm.getDeadManHours(),
                        onAnswerCall = vm::answerIncomingCall,
                        onDeclineBusyCall = vm::declineBusyCall,
                        onToggleClir = vm::toggleClir,
                        onDialPrivate = vm::dialPrivate,
                        onDialVoip = vm::dialVoip,
                        onSaveVoipConfig = vm::saveVoipConfig,
                        onGenerateWebRtcLink = vm::generateWebRtcLink,
                        onStartHeartbeat = vm::startHeartbeatService,
                        onStopHeartbeat = vm::stopHeartbeatService,
                        onRunBriefingNow = vm::runBriefingNow,
                        onEnableDeviceAdmin = {
                            specialSettingsLauncher.launch(container.deviceAdminController.buildEnableAdminIntent())
                        },
                        onDisableDeviceAdmin = vm::disableDeviceAdmin,
                        onProvisionWorkProfile = {
                            runCatching {
                                specialSettingsLauncher.launch(container.deviceAdminController.buildManagedProfileIntent())
                            }
                        },
                        onToggleAntiTheftArmed = vm::toggleAntiTheftArmed,
                        onToggleQuickSettingsGuard = vm::toggleQuickSettingsGuard,
                        onCaptureSimBaseline = vm::captureSimBaseline,
                        onCheckSimTamper = vm::checkSimTamper,
                        onOwnerCheckIn = vm::ownerCheckIn,
                        onUpdateRelayAndDeadMan = vm::updateRelayAndDeadMan,
                        onTestSignedCommand = vm::testSignedCommand,
                        onCreateSignedJson = vm::createSignedCommandJson
                    )
                    ClawTab.HEALTH -> OnboardingHealthScreen(
                        checklist = checklist,
                        health = health,
                        restrictedGuideAck = restrictedAck,
                        xosGuideAck = xosAck,
                        onRequestRuntimePermission = { perm -> runtimePermissionLauncher.launch(perm) },
                        onLaunchSpecialPermission = launchSpecialPermission,
                        onToggleRestrictedAck = vm::setRestrictedGuideAcknowledged,
                        onToggleXosAck = vm::setXosGuideAcknowledged,
                        onRefreshHealth = vm::refreshSystemAndPermissions
                    )
                    ClawTab.MEMORY -> MemorySkillsScreen(
                        snapshot = memorySnapshot,
                        skills = skills,
                        identityTiles = identityTiles,
                        identityBusy = identityBusy,
                        identityStatus = identityStatus,
                        voiceSamplesCount = voiceState.enrolledSamplesCount,
                        voicePartsCount = voiceState.voiceprintParts.size,
                        isBatchImportingVoice = voiceState.isBatchImporting,
                        voiceImportProgress = voiceState.importProgressLabel,
                        faceSamplesCount = cameraState.enrolledFacesCount,
                        onPickVoiceAudioFile = { voiceAudioPicker.launch(arrayOf("audio/*")) },
                        onPickFaceEnrollPhoto = {
                            faceEnrollPhotoPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        },
                        onPickPersonalDocumentFile = { title ->
                            pendingDocTileTitle = title
                            personalDocPicker.launch(arrayOf("text/*", "application/pdf", "application/json", "image/*", "*/*"))
                        },
                        onAddManualIdentityTile = vm::addManualIdentityTile,
                        onDeleteIdentityTile = vm::deleteIdentityTile,
                        onScanPhoneIntoMemory = vm::scanPhoneIntoMemory,
                        onSaveMarkdown = vm::saveMarkdown,
                        onCompactHistory = vm::forceCompactHistory,
                        onSaveSkill = vm::saveSkill,
                        onTriggerExportBackup = { pass ->
                            pendingBackupPassphrase = pass
                            exportBackupLauncher.launch("clawos_vault_backup.clawenc")
                        },
                        onTriggerImportBackup = { pass ->
                            pendingBackupPassphrase = pass
                            importBackupLauncher.launch(arrayOf("*/*"))
                        }
                    )
                    ClawTab.SETTINGS -> SettingsProvidersScreen(
                        providers = providers,
                        profile = profile,
                        githubTokenInitial = vm.getGithubToken(),
                        hfTokenInitial = vm.getHuggingFaceToken(),
                        autoCheckOta = autoCheckOta,
                        otaStatus = otaStatus,
                        otaPermissions = otaPermissions,
                        crashes = crashes,
                        localLlmState = localLlmState,
                        localModelCatalog = vm.getLocalModelCatalog(),
                        getApiKey = vm::getApiKey,
                        getLatestCrashText = vm::getLatestCrashText,
                        onDownloadLocalModel = vm::downloadLocalModel,
                        onCancelLocalDownload = vm::cancelLocalModelDownload,
                        onClearPartialLocalDownloads = vm::clearPartialLocalDownloads,
                        onSaveHfToken = vm::saveHuggingFaceToken,
                        onPickLocalModelFile = { localModelPicker.launch(arrayOf("*/*")) },
                        onReloadLocalModel = vm::reloadLocalModel,
                        onUnloadLocalModel = vm::unloadLocalModel,
                        onUpsertProvider = vm::upsertProvider,
                        onAddCustomProvider = vm::addCustomProvider,
                        onDeleteCustomProvider = vm::deleteCustomProvider,
                        onUpdateProfile = vm::updateProfile,
                        onToggleAutoCheckOta = vm::toggleAutoCheckOta,
                        onCheckOta = vm::checkOtaUpdate,
                        onDownloadOta = vm::downloadOtaUpdate,
                        onInstallOta = vm::installOtaUpdate,
                        onSaveOtaToDownloads = vm::saveOtaApkToDownloads,
                        onDeactivateAdminAndUninstall = vm::deactivateAdminAndUninstallOldApp,
                        onDisableDeviceAdmin = vm::disableDeviceAdmin,
                        onTryInstallOtaApk = { file -> vm.tryInstallOtaApk(file) },
                        onTryInstallOtaFallbackViewer = vm::tryInstallOtaFallbackViewer,
                        onOpenUnknownAppsSettings = {
                            runCatching {
                                specialSettingsLauncher.launch(container.updateManager.buildInstallUnknownAppsIntent())
                            }
                        },
                        onOpenAppInfoSettings = {
                            runCatching {
                                specialSettingsLauncher.launch(container.updateManager.buildAppDetailsIntent())
                            }
                        },
                        onOpenBatterySettings = {
                            runCatching {
                                specialSettingsLauncher.launch(container.updateManager.buildBatteryOptimizationIntent())
                            }
                        },
                        onOpenNotificationSettings = {
                            runCatching {
                                specialSettingsLauncher.launch(container.updateManager.buildNotificationSettingsIntent())
                            }
                        },
                        onClearCrashes = vm::clearCrashes
                    )
                }
            }
        }
    }
}
