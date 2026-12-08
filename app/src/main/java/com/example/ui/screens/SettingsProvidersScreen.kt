package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.ai.LocalLlmModelSpec
import com.example.ai.LocalLlmState
import com.example.core.AIProviderConfig
import com.example.core.CrashRecord
import com.example.core.OwnerVaultProfile
import com.example.core.ProviderProtocol
import com.example.core.ProviderTier
import com.example.ota.OtaPermissionsSnapshot
import com.example.ota.OtaStatus
import com.example.ui.theme.AmberSecondary
import com.example.ui.theme.CrimsonError
import com.example.ui.theme.CyanPrimary
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.MonoFontFamily
import java.io.File

@Composable
fun SettingsProvidersScreen(
    providers: List<AIProviderConfig>,
    profile: OwnerVaultProfile,
    githubTokenInitial: String,
    hfTokenInitial: String,
    autoCheckOta: Boolean,
    otaStatus: OtaStatus,
    otaPermissions: OtaPermissionsSnapshot,
    crashes: List<CrashRecord>,
    localLlmState: LocalLlmState,
    localModelCatalog: List<LocalLlmModelSpec>,
    getApiKey: (String) -> String,
    getLatestCrashText: () -> String,
    onDownloadLocalModel: (LocalLlmModelSpec) -> Unit,
    onCancelLocalDownload: () -> Unit,
    onClearPartialLocalDownloads: () -> Unit,
    onSaveHfToken: (String) -> Unit,
    onPickLocalModelFile: () -> Unit,
    onReloadLocalModel: () -> Unit,
    onUnloadLocalModel: (Boolean) -> Unit,
    onUpsertProvider: (AIProviderConfig, String?) -> Unit,
    onAddCustomProvider: (String, String, String, ProviderTier, String) -> Unit,
    onDeleteCustomProvider: (String) -> Unit,
    onUpdateProfile: (OwnerVaultProfile, String?) -> Unit,
    onToggleAutoCheckOta: (Boolean) -> Unit,
    onCheckOta: () -> Unit,
    onDownloadOta: (OtaStatus.UpdateAvailable) -> Unit,
    onInstallOta: (OtaStatus.ReadyToInstall) -> Unit,
    onSaveOtaToDownloads: (File, String) -> Unit,
    onDeactivateAdminAndUninstall: () -> Unit,
    onDisableDeviceAdmin: () -> Unit,
    onTryInstallOtaApk: (File) -> Unit,
    onTryInstallOtaFallbackViewer: (File) -> Unit,
    onOpenUnknownAppsSettings: () -> Unit,
    onOpenAppInfoSettings: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onClearCrashes: () -> Unit
) {
    val context = LocalContext.current

    var editingProvider by remember { mutableStateOf<AIProviderConfig?>(null) }
    var showAddCustom by remember { mutableStateOf(false) }
    var showCrashDialog by remember { mutableStateOf(false) }

    var ownerName by remember(profile) { mutableStateOf(profile.ownerName) }
    var emergencyPin by remember(profile) { mutableStateOf(profile.emergencyPin) }
    var shippingAddress by remember(profile) { mutableStateOf(profile.shippingAddress) }
    var fiverrBio by remember(profile) { mutableStateOf(profile.fiverrBio) }
    var dailyBudgetText by remember(profile) { mutableStateOf(profile.dailyTokenBudget.toString()) }
    var githubRepo by remember(profile) { mutableStateOf(profile.githubRepo) }
    var githubToken by remember(githubTokenInitial) { mutableStateOf(githubTokenInitial) }
    var hfToken by remember(hfTokenInitial) { mutableStateOf(hfTokenInitial) }
    var mobileGuard by remember(profile) { mutableStateOf(profile.mobileDataGuardEnabled) }
    var forcedOffline by remember(profile) { mutableStateOf(profile.offlineModeForced) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "AI Router & Vault Settings",
                        style = MaterialTheme.typography.headlineMedium,
                        color = CyanPrimary
                    )
                    Text(
                        text = "Built-in 2B-3B On-Device LLM + Free Cloud Auto-Failover.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Built-In On-Device 2B-3B AI (LiteRT-LM) Card
        item {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.Default.Memory, contentDescription = null, tint = CyanPrimary)
                            Text(
                                text = "Built-In 2B–3B AI Engine (Offline)",
                                style = MaterialTheme.typography.titleMedium
                            )
                        }
                        Surface(
                            color = if (localLlmState.modelReady) {
                                MaterialTheme.colorScheme.tertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.secondaryContainer
                            },
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = when {
                                    localLlmState.modelReady -> "READY (${localLlmState.activeBackend})"
                                    localLlmState.isLoading -> "LOADING..."
                                    localLlmState.isDownloading -> "DOWNLOADING"
                                    else -> "NEEDS MODEL"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (localLlmState.modelReady) EmeraldSuccess else AmberSecondary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }

                    Text(
                        text = localLlmState.statusMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (localLlmState.modelReady) EmeraldSuccess else MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    if (localLlmState.freeStorageGb > 0f) {
                        Text(
                            text = "Free storage: ${String.format("%.1f", localLlmState.freeStorageGb)} GB • Resumable HTTP Range + auto-retry active",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = MonoFontFamily,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    if (localLlmState.hasPartialDownload && !localLlmState.isDownloading) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = localLlmState.partialFileSummary,
                                style = MaterialTheme.typography.labelSmall,
                                color = AmberSecondary,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = onClearPartialLocalDownloads) {
                                Text("Clear Partial", color = CrimsonError)
                            }
                        }
                    }

                    if (localLlmState.isDownloading) {
                        val prog = (localLlmState.downloadProgressPercent / 100f).coerceIn(0f, 1f)
                        if (localLlmState.totalMb > 0L) {
                            LinearProgressIndicator(progress = { prog }, modifier = Modifier.fillMaxWidth())
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                        OutlinedButton(
                            onClick = onCancelLocalDownload,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Pause / Save Progress")
                        }
                    } else if (localLlmState.isLoading) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }

                    localLlmState.lastError?.let { err ->
                        Text(
                            text = err,
                            color = CrimsonError,
                            style = MaterialTheme.typography.labelSmall
                        )
                    }

                    localModelCatalog.forEach { spec ->
                        val badge = if (spec.isGated) "HF Token" else "Open"
                        Button(
                            onClick = { onDownloadLocalModel(spec) },
                            enabled = !localLlmState.isDownloading && !localLlmState.isLoading,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("download_model_${spec.id}")
                        ) {
                            Icon(Icons.Default.Download, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("[$badge] ${spec.displayName} (${spec.approxSizeLabel})")
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = hfToken,
                            onValueChange = { hfToken = it },
                            label = { Text("HuggingFace Token (only needed for Gemma)") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedButton(onClick = { onSaveHfToken(hfToken) }) {
                            Text("Save")
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onPickLocalModelFile,
                            enabled = !localLlmState.isDownloading && !localLlmState.isLoading,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("import_litertlm_button")
                        ) {
                            Icon(Icons.Default.FolderOpen, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Import .litertlm")
                        }
                        if (localLlmState.modelReady || localLlmState.modelPath.isNotBlank()) {
                            OutlinedButton(
                                onClick = {
                                    if (localLlmState.modelReady) onUnloadLocalModel(false) else onReloadLocalModel()
                                }
                            ) {
                                Text(if (localLlmState.modelReady) "Unload" else "Load")
                            }
                        }
                    }
                    if (localLlmState.modelPath.isNotBlank()) {
                        TextButton(onClick = { onUnloadLocalModel(true) }) {
                            Text("Delete Local Model File (${File(localLlmState.modelPath).name})", color = CrimsonError)
                        }
                    }
                }
            }
        }

        // OTA Updater Card
        item {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Default.SystemUpdate, contentDescription = null, tint = CyanPrimary)
                        Text(
                            text = "In-Place GitHub OTA Updater (v${BuildConfig.VERSION_NAME})",
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                    OutlinedTextField(
                        value = githubRepo,
                        onValueChange = { githubRepo = it },
                        label = { Text("GitHub Repo (owner/repo)") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("github_repo_input")
                    )
                    OutlinedTextField(
                        value = githubToken,
                        onValueChange = { githubToken = it },
                        label = { Text("Private Repo Token (optional)") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Auto-Check GitHub OTA on Launch")
                        Switch(checked = autoCheckOta, onCheckedChange = onToggleAutoCheckOta)
                    }

                    when (otaStatus) {
                        is OtaStatus.Idle -> Unit
                        is OtaStatus.Checking -> LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        is OtaStatus.UpToDate -> Text(
                            text = "Up to date (v${otaStatus.currentVersion}).",
                            color = EmeraldSuccess,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        is OtaStatus.UpdateAvailable -> {
                            Text(
                                text = "Update v${otaStatus.remoteVersion} available (${otaStatus.assetSizeBytes / 1024} KB)",
                                color = AmberSecondary,
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(otaStatus.releaseNotes, style = MaterialTheme.typography.bodyMedium)
                            Button(onClick = { onDownloadOta(otaStatus) }) {
                                Text("Download APK")
                            }
                        }
                        is OtaStatus.Downloading -> {
                            Text("Downloading APK: ${otaStatus.progressPercent}%", style = MaterialTheme.typography.labelLarge)
                            LinearProgressIndicator(
                                progress = { otaStatus.progressPercent / 100f },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        is OtaStatus.ReadyToInstall -> {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = { onInstallOta(otaStatus) }) {
                                        Text("Install v${otaStatus.remoteVersion}")
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            onSaveOtaToDownloads(otaStatus.apkFile, otaStatus.remoteVersion)
                                        }
                                    ) {
                                        Text("Save APK")
                                    }
                                }
                                TextButton(onClick = { onTryInstallOtaFallbackViewer(otaStatus.apkFile) }) {
                                    Text("Fallback System Package Installer")
                                }
                            }
                        }
                        is OtaStatus.Installing -> {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Text(
                                text = otaStatus.message,
                                color = CyanPrimary,
                                style = MaterialTheme.typography.bodyMedium
                            )
                            TextButton(onClick = { onTryInstallOtaFallbackViewer(otaStatus.apkFile) }) {
                                Text("Open System Installer Manually")
                            }
                        }
                        is OtaStatus.SignatureMismatch -> {
                            Text(
                                text = otaStatus.reason,
                                color = AmberSecondary,
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Button(
                                onClick = {
                                    onSaveOtaToDownloads(otaStatus.apkFile, otaStatus.remoteVersion)
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("1. Save v${otaStatus.remoteVersion} APK to Downloads")
                            }
                            OutlinedButton(
                                onClick = onDeactivateAdminAndUninstall,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("2. Disable Admin & Uninstall Old App")
                            }
                            TextButton(onClick = { onTryInstallOtaApk(otaStatus.apkFile) }) {
                                Text("Try Install Anyway")
                            }
                        }
                        is OtaStatus.Error -> {
                            Text(
                                text = otaStatus.message,
                                color = CrimsonError,
                                style = MaterialTheme.typography.bodyMedium
                            )
                            otaStatus.apkFile?.let { file ->
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = { onTryInstallOtaFallbackViewer(file) }) {
                                        Text("System Installer")
                                    }
                                    OutlinedButton(onClick = { onSaveOtaToDownloads(file, "latest") }) {
                                        Text("Save APK")
                                    }
                                }
                            }
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                onUpdateProfile(
                                    profile.copy(githubRepo = githubRepo.trim()),
                                    githubToken
                                )
                            }
                        ) {
                            Text("Save Repo")
                        }
                        Button(
                            onClick = {
                                onUpdateProfile(
                                    profile.copy(githubRepo = githubRepo.trim()),
                                    githubToken
                                )
                                onCheckOta()
                            },
                            modifier = Modifier.testTag("check_ota_button")
                        ) {
                            Text("Check OTA Update")
                        }
                    }

                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                    Text(
                        text = "ANDROID UPDATE PERMISSIONS & UNBLOCK SETTINGS",
                        style = MaterialTheme.typography.labelSmall,
                        color = CyanPrimary
                    )
                    Text(
                        text = "Android আপডেট ব্লক করলে নিচের পারমিশনগুলো সরাসরি চালু করুন (Android 13+ এ App Info → ⋮ → Allow restricted settings দিন):",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    OtaPermissionRow(
                        title = "Install Unknown Apps",
                        granted = otaPermissions.canInstallUnknownApps,
                        buttonLabel = if (otaPermissions.canInstallUnknownApps) "Allowed" else "Allow Now",
                        onClick = onOpenUnknownAppsSettings,
                        testTag = "ota_perm_unknown_apps"
                    )
                    OtaPermissionRow(
                        title = "App Info / Restricted Settings",
                        granted = true,
                        neutralLabel = "OPEN SETTINGS",
                        buttonLabel = "App Info",
                        onClick = onOpenAppInfoSettings,
                        testTag = "ota_perm_app_info"
                    )
                    OtaPermissionRow(
                        title = "Battery Optimization Unrestricted",
                        granted = otaPermissions.isBatteryExempt,
                        buttonLabel = if (otaPermissions.isBatteryExempt) "Exempt" else "Allow",
                        onClick = onOpenBatterySettings,
                        testTag = "ota_perm_battery"
                    )
                    OtaPermissionRow(
                        title = "Notifications (OTA Progress)",
                        granted = otaPermissions.canPostNotifications,
                        buttonLabel = if (otaPermissions.canPostNotifications) "On" else "Enable",
                        onClick = onOpenNotificationSettings,
                        testTag = "ota_perm_notif"
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (otaPermissions.isDeviceAdminActive) {
                            OutlinedButton(
                                onClick = onDisableDeviceAdmin,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.AdminPanelSettings, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("Turn Off Admin")
                            }
                        }
                        OutlinedButton(
                            onClick = onDeactivateAdminAndUninstall,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Security, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Clean Uninstall")
                        }
                    }
                }
            }
        }

        // Owner Vault & Guards
        item {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "OWNER VAULT & COST GUARDS",
                        style = MaterialTheme.typography.labelSmall,
                        color = CyanPrimary
                    )
                    OutlinedTextField(
                        value = ownerName,
                        onValueChange = { ownerName = it },
                        label = { Text("Owner Display Name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = emergencyPin,
                        onValueChange = { emergencyPin = it },
                        label = { Text("Emergency PIN (for Vault/Lock)") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = shippingAddress,
                        onValueChange = { shippingAddress = it },
                        label = { Text("Shipping Address (for Checkout Autofill)") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = fiverrBio,
                        onValueChange = { fiverrBio = it },
                        label = { Text("Fiverr / Creator Profile Notes") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = dailyBudgetText,
                        onValueChange = { dailyBudgetText = it.filter(Char::isDigit) },
                        label = { Text("Daily API Token Budget") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Mobile Data Guard (Warn heavy calls off Wi-Fi)")
                        Switch(checked = mobileGuard, onCheckedChange = { mobileGuard = it })
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Force Offline Basic Mode")
                        Switch(checked = forcedOffline, onCheckedChange = { forcedOffline = it })
                    }
                    Button(
                        onClick = {
                            onUpdateProfile(
                                profile.copy(
                                    ownerName = ownerName.ifBlank { "Boss" },
                                    emergencyPin = emergencyPin.ifBlank { "2580" },
                                    shippingAddress = shippingAddress,
                                    fiverrBio = fiverrBio,
                                    dailyTokenBudget = dailyBudgetText.toIntOrNull()?.coerceAtLeast(1000) ?: 150_000,
                                    mobileDataGuardEnabled = mobileGuard,
                                    offlineModeForced = forcedOffline,
                                    githubRepo = githubRepo.trim()
                                ),
                                githubToken
                            )
                        },
                        modifier = Modifier.testTag("save_vault_profile_button")
                    ) {
                        Text("Save Encrypted Vault Profile")
                    }
                }
            }
        }

        // Providers Header
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "AI Providers (${providers.size})",
                    style = MaterialTheme.typography.titleLarge
                )
                OutlinedButton(
                    onClick = { showAddCustom = true },
                    modifier = Modifier.testTag("add_custom_provider_button")
                ) {
                    Icon(Icons.Default.Add, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Custom AI")
                }
            }
        }

        items(providers, key = { it.id }) { provider ->
            val isLocalEngine = provider.protocol == ProviderProtocol.LOCAL_LITERT
            val isBuiltInAuto = provider.protocol == ProviderProtocol.FIREBASE_AI
            val hasKey = (isLocalEngine && localLlmState.modelReady) || isBuiltInAuto || getApiKey(provider.id).isNotBlank()
            val keyBadgeText = when {
                isLocalEngine && localLlmState.modelReady -> "On-Device Ready (${localLlmState.activeBackend})"
                isLocalEngine -> "Download Model Above"
                isBuiltInAuto && provider.enabled -> "Auto-Connected (Free)"
                isBuiltInAuto -> "Auto Mode Paused"
                hasKey -> "API Key Encrypted"
                else -> "No Key Set"
            }
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(provider.name, style = MaterialTheme.typography.titleMedium)
                            Surface(
                                color = if (provider.tier == ProviderTier.FREE) {
                                    MaterialTheme.colorScheme.tertiaryContainer
                                } else {
                                    MaterialTheme.colorScheme.secondaryContainer
                                },
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    text = provider.tier.name,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (provider.tier == ProviderTier.FREE) EmeraldSuccess else AmberSecondary,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        Text(
                            text = "${provider.modelName} • P${provider.priority} • $keyBadgeText",
                            fontFamily = MonoFontFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (hasKey && provider.enabled) CyanPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (provider.isCustom) {
                        IconButton(onClick = { onDeleteCustomProvider(provider.id) }) {
                            Icon(Icons.Default.Delete, contentDescription = "Delete custom provider", tint = CrimsonError)
                        }
                    }
                    OutlinedButton(onClick = { editingProvider = provider }) {
                        Text("Edit")
                    }
                }
            }
        }

        // Crash Catcher Card
        item {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            Icons.Default.BugReport,
                            contentDescription = "Crash viewer",
                            tint = if (crashes.isEmpty()) EmeraldSuccess else CrimsonError
                        )
                        Column {
                            Text("CrashCatcher Diagnostics", style = MaterialTheme.typography.titleMedium)
                            Text(
                                text = "${crashes.size} recorded crash logs",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = { showCrashDialog = true },
                        modifier = Modifier.testTag("open_crash_viewer_button")
                    ) {
                        Text("View Logs")
                    }
                }
            }
        }
    }

    if (editingProvider != null) {
        val current = editingProvider!!
        var modelName by remember(current) { mutableStateOf(current.modelName) }
        var baseUrl by remember(current) { mutableStateOf(current.baseUrl) }
        var apiKey by remember(current) { mutableStateOf(getApiKey(current.id)) }
        var tier by remember(current) { mutableStateOf(current.tier) }
        var enabled by remember(current) { mutableStateOf(current.enabled) }
        var priorityText by remember(current) { mutableStateOf(current.priority.toString()) }

        AlertDialog(
            onDismissRequest = { editingProvider = null },
            title = { Text(current.name) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (current.protocol == ProviderProtocol.LOCAL_LITERT) {
                        Text(
                            text = "Built-in LiteRT-LM 2B-3B on-device engine — downloads/imports weights above and runs offline inside ClawOS.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = CyanPrimary
                        )
                    } else if (current.protocol == ProviderProtocol.FIREBASE_AI) {
                        Text(
                            text = "Built-in Firebase AI Logic (App Check) — automatically connected without any API key.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = EmeraldSuccess
                        )
                    } else {
                        OutlinedTextField(
                            value = baseUrl,
                            onValueChange = { baseUrl = it },
                            label = { Text("Base URL") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    OutlinedTextField(
                        value = modelName,
                        onValueChange = { modelName = it },
                        label = { Text("Model Name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (current.protocol != ProviderProtocol.FIREBASE_AI && current.protocol != ProviderProtocol.LOCAL_LITERT) {
                        OutlinedTextField(
                            value = apiKey,
                            onValueChange = { apiKey = it },
                            label = { Text("API Key (Encrypted in Keystore)") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    OutlinedTextField(
                        value = priorityText,
                        onValueChange = { priorityText = it.filter(Char::isDigit) },
                        label = { Text("Priority (lower runs first)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = tier == ProviderTier.FREE,
                            onClick = { tier = ProviderTier.FREE },
                            label = { Text("FREE Tier") }
                        )
                        FilterChip(
                            selected = tier == ProviderTier.PAID,
                            onClick = { tier = ProviderTier.PAID },
                            label = { Text("PAID Tier") }
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Enabled in Router")
                        Switch(checked = enabled, onCheckedChange = { enabled = it })
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    onUpsertProvider(
                        current.copy(
                            baseUrl = baseUrl.trim(),
                            modelName = modelName.trim(),
                            tier = tier,
                            enabled = enabled,
                            priority = priorityText.toIntOrNull() ?: current.priority
                        ),
                        apiKey
                    )
                    editingProvider = null
                }) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { editingProvider = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showAddCustom) {
        var name by remember { mutableStateOf("") }
        var baseUrl by remember { mutableStateOf("https://") }
        var modelName by remember { mutableStateOf("") }
        var apiKey by remember { mutableStateOf("") }
        var tier by remember { mutableStateOf(ProviderTier.FREE) }

        AlertDialog(
            onDismissRequest = { showAddCustom = false },
            title = { Text("Add Custom OpenAI-Compatible AI") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Provider Name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = baseUrl,
                        onValueChange = { baseUrl = it },
                        label = { Text("Base URL (ending in /v1)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = modelName,
                        onValueChange = { modelName = it },
                        label = { Text("Model ID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = apiKey,
                        onValueChange = { apiKey = it },
                        label = { Text("API Key") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = tier == ProviderTier.FREE,
                            onClick = { tier = ProviderTier.FREE },
                            label = { Text("FREE") }
                        )
                        FilterChip(
                            selected = tier == ProviderTier.PAID,
                            onClick = { tier = ProviderTier.PAID },
                            label = { Text("PAID") }
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = name.isNotBlank() && baseUrl.startsWith("http") && modelName.isNotBlank(),
                    onClick = {
                        onAddCustomProvider(name, baseUrl, modelName, tier, apiKey)
                        showAddCustom = false
                    }
                ) {
                    Text("Add Provider")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddCustom = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showCrashDialog) {
        val latest = getLatestCrashText()
        AlertDialog(
            onDismissRequest = { showCrashDialog = false },
            title = { Text("CrashCatcher Log Viewer") },
            text = {
                OutlinedTextField(
                    value = latest,
                    onValueChange = {},
                    readOnly = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 180.dp, max = 340.dp)
                )
            },
            confirmButton = {
                Button(onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("ClawOS Crash Log", latest))
                    Toast.makeText(context, "Crash log copied", Toast.LENGTH_SHORT).show()
                }) {
                    Icon(Icons.Default.ContentCopy, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Copy")
                }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        onClearCrashes()
                        showCrashDialog = false
                    }) {
                        Text("Clear")
                    }
                    TextButton(onClick = { showCrashDialog = false }) {
                        Text("Close")
                    }
                }
            }
        )
    }
}

@Composable
private fun OtaPermissionRow(
    title: String,
    granted: Boolean,
    buttonLabel: String,
    neutralLabel: String? = null,
    testTag: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = if (granted) Icons.Default.CheckCircle else Icons.Default.Warning,
            contentDescription = null,
            tint = if (granted) EmeraldSuccess else AmberSecondary
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = neutralLabel ?: if (granted) "GRANTED" else "NEEDED (TAP BUTTON)",
                style = MaterialTheme.typography.labelSmall,
                color = if (granted) EmeraldSuccess else AmberSecondary
            )
        }
        OutlinedButton(
            onClick = onClick,
            modifier = Modifier.testTag(testTag)
        ) {
            Text(buttonLabel)
        }
    }
}
