package com.example.ui.screens

import android.app.role.RoleManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import com.example.comms.CallOrchestratorState
import com.example.comms.VoipConfig
import com.example.security.AntiTheftState
import com.example.service.HeartbeatStatus
import com.example.ui.theme.AmberSecondary
import com.example.ui.theme.CrimsonError
import com.example.ui.theme.CyanPrimary
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.MonoFontFamily

@Composable
fun GuardCallsScreen(
    callState: CallOrchestratorState,
    voipConfig: VoipConfig,
    notifListenerConnected: Boolean,
    heartbeatStatus: HeartbeatStatus,
    antiTheftState: AntiTheftState,
    hmacSecret: String,
    remoteRelayUrlInitial: String,
    deadManHoursInitial: Int,
    onAnswerCall: () -> Unit,
    onDeclineBusyCall: () -> Unit,
    onToggleClir: (Boolean) -> Unit,
    onDialPrivate: (String) -> Unit,
    onDialVoip: (String) -> Unit,
    onSaveVoipConfig: (VoipConfig) -> Unit,
    onGenerateWebRtcLink: () -> String,
    onStartHeartbeat: () -> Unit,
    onStopHeartbeat: () -> Unit,
    onRunBriefingNow: () -> Unit,
    onEnableDeviceAdmin: () -> Unit,
    onDisableDeviceAdmin: () -> Unit,
    onProvisionWorkProfile: () -> Unit,
    onToggleAntiTheftArmed: (Boolean) -> Unit,
    onToggleQuickSettingsGuard: (Boolean) -> Unit,
    onCaptureSimBaseline: () -> Unit,
    onCheckSimTamper: () -> Unit,
    onOwnerCheckIn: () -> Unit,
    onUpdateRelayAndDeadMan: (String, Int) -> Unit,
    onTestSignedCommand: (String) -> Unit,
    onCreateSignedJson: (String) -> String
) {
    val context = LocalContext.current
    var dialNumber by remember { mutableStateOf("") }
    var sipUri by remember(voipConfig) { mutableStateOf(voipConfig.sipUri) }
    var twilioSid by remember(voipConfig) { mutableStateOf(voipConfig.twilioAccountSid) }
    var twilioToken by remember(voipConfig) { mutableStateOf(voipConfig.twilioAuthToken) }
    var twilioFrom by remember(voipConfig) { mutableStateOf(voipConfig.twilioFromNumber) }
    var webrtcDomain by remember(voipConfig) { mutableStateOf(voipConfig.webrtcBaseDomain) }
    var relayUrl by remember(remoteRelayUrlInitial) { mutableStateOf(remoteRelayUrlInitial) }
    var deadManHours by remember(deadManHoursInitial) { mutableStateOf(deadManHoursInitial.toString()) }
    var signedCmdPreview by remember { mutableStateOf("") }

    val launcherAliasComp = remember {
        ComponentName(context.packageName, "${context.packageName}.ClawLauncherAlias")
    }
    var launcherEnabled by remember {
        mutableStateOf(
            context.packageManager.getComponentEnabledSetting(launcherAliasComp) ==
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text(
                text = "Calls, Heartbeat & Anti-Theft",
                style = MaterialTheme.typography.headlineMedium,
                color = CyanPrimary
            )
            Text(
                text = "Smart Call Announcer, Private/WebRTC Comms, 24/7 XOS Watchdog, and Non-Rooted Device Admin Anti-Theft.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // Active Incoming Call Triage Card
        if (callState.activeIncomingCall != null) {
            val active = callState.activeIncomingCall
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "INCOMING ${active.channel} CALL",
                            style = MaterialTheme.typography.labelSmall,
                            color = CyanPrimary
                        )
                        Text(active.callerLabel, style = MaterialTheme.typography.headlineMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = onAnswerCall,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Call, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("Receive")
                            }
                            Button(
                                onClick = onDeclineBusyCall,
                                colors = ButtonDefaults.buttonColors(containerColor = CrimsonError),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.CallEnd, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("Busy + Reply")
                            }
                        }
                    }
                }
            }
        }

        // 1. Smart Call Announcer & Private Comms
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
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
                            Icon(Icons.Default.NotificationsActive, contentDescription = null, tint = CyanPrimary)
                            Text("Smart Call Announcer", style = MaterialTheme.typography.titleMedium)
                        }
                        Text(
                            text = if (notifListenerConnected) "LISTENER ON" else "LISTENER OFF",
                            fontFamily = MonoFontFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (notifListenerConnected) EmeraldSuccess else AmberSecondary
                        )
                    }
                    Text(callState.lastCallActionLog, style = MaterialTheme.typography.bodyMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                context.startActivity(
                                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Notification Listener")
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            OutlinedButton(
                                onClick = {
                                    val rm = context.getSystemService(RoleManager::class.java)
                                    if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING)) {
                                        runCatching {
                                            context.startActivity(
                                                rm.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING)
                                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            )
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Call Screening Role")
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Use #31# Private Caller ID (CLIR)")
                        Switch(checked = callState.clirPrivateEnabled, onCheckedChange = onToggleClir)
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = dialNumber,
                            onValueChange = { dialNumber = it },
                            label = { Text("Phone / sip:user@host") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            enabled = dialNumber.isNotBlank(),
                            onClick = { onDialPrivate(dialNumber) }
                        ) {
                            Text("SIM")
                        }
                        OutlinedButton(
                            enabled = dialNumber.isNotBlank(),
                            onClick = { onDialVoip(dialNumber) }
                        ) {
                            Text("VoIP")
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { onGenerateWebRtcLink() },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("generate_webrtc_button")
                        ) {
                            Icon(Icons.Default.Link, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("1-Time WebRTC Link")
                        }
                        if (callState.lastGeneratedWebRtcLink.isNotBlank()) {
                            OutlinedButton(
                                onClick = {
                                    val share = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(
                                            Intent.EXTRA_TEXT,
                                            "Join my private encrypted WebRTC call: ${callState.lastGeneratedWebRtcLink}"
                                        )
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(Intent.createChooser(share, "Share WebRTC Call Link").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                }
                            ) {
                                Icon(Icons.Default.Share, contentDescription = "Share link")
                            }
                        }
                    }
                    if (callState.lastGeneratedWebRtcLink.isNotBlank()) {
                        Text(
                            text = callState.lastGeneratedWebRtcLink,
                            fontFamily = MonoFontFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = CyanPrimary
                        )
                    }

                    OutlinedTextField(
                        value = sipUri,
                        onValueChange = { sipUri = it },
                        label = { Text("Optional SIP URI") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = twilioSid,
                        onValueChange = { twilioSid = it },
                        label = { Text("Optional Twilio Account SID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = twilioToken,
                        onValueChange = { twilioToken = it },
                        label = { Text("Twilio Auth Token") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = twilioFrom,
                            onValueChange = { twilioFrom = it },
                            label = { Text("Twilio From #") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = webrtcDomain,
                            onValueChange = { webrtcDomain = it },
                            label = { Text("WebRTC Host") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            onSaveVoipConfig(
                                VoipConfig(sipUri, twilioSid, twilioToken, twilioFrom, webrtcDomain)
                            )
                        }
                    ) {
                        Text("Save VoIP / WebRTC Config")
                    }
                }
            }
        }

        // 2. 24/7 Heartbeat & Optional Default Launcher
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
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
                            Icon(Icons.Default.Favorite, contentDescription = null, tint = CyanPrimary)
                            Text("24/7 Heartbeat & XOS Watchdog", style = MaterialTheme.typography.titleMedium)
                        }
                        Text(
                            text = if (heartbeatStatus.isRunning) "RUNNING" else "STOPPED",
                            fontFamily = MonoFontFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (heartbeatStatus.isRunning) EmeraldSuccess else AmberSecondary
                        )
                    }
                    Text(
                        text = heartbeatStatus.lastBriefingSummary,
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (heartbeatStatus.xosPermissionHealthAlert != null) {
                        Text(
                            text = heartbeatStatus.xosPermissionHealthAlert,
                            color = CrimsonError,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = if (heartbeatStatus.isRunning) onStopHeartbeat else onStartHeartbeat,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("toggle_heartbeat_button")
                        ) {
                            Text(if (heartbeatStatus.isRunning) "Stop 24/7 Service" else "Start 24/7 Service")
                        }
                        OutlinedButton(
                            onClick = onRunBriefingNow,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Daily Briefing")
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Enable Optional Default Launcher Mode")
                        Switch(
                            checked = launcherEnabled,
                            onCheckedChange = { enable ->
                                launcherEnabled = enable
                                context.packageManager.setComponentEnabledSetting(
                                    launcherAliasComp,
                                    if (enable) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                                    else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                                    PackageManager.DONT_KILL_APP
                                )
                            }
                        )
                    }
                }
            }
        }

        // 3. No-Reset Anti-Theft Guard
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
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
                            Icon(Icons.Default.Security, contentDescription = null, tint = CyanPrimary)
                            Text("No-Reset Anti-Theft Guard", style = MaterialTheme.typography.titleMedium)
                        }
                        Text(
                            text = if (antiTheftState.isDeviceAdminActive) "ADMIN OK" else "ADMIN OFF",
                            fontFamily = MonoFontFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (antiTheftState.isDeviceAdminActive) EmeraldSuccess else CrimsonError
                        )
                    }

                    Text(
                        text = antiTheftState.lastRemoteCommandStatus,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (antiTheftState.simTamperAlert || antiTheftState.deadManTriggered) CrimsonError else MaterialTheme.colorScheme.onSurface
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (antiTheftState.isDeviceAdminActive) {
                            OutlinedButton(
                                onClick = onDisableDeviceAdmin,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("disable_device_admin_button")
                            ) {
                                Icon(Icons.Default.Shield, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("Deactivate Admin")
                            }
                        } else {
                            Button(
                                onClick = onEnableDeviceAdmin,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("enable_device_admin_button")
                            ) {
                                Icon(Icons.Default.Shield, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("Activate Admin")
                            }
                        }
                        OutlinedButton(
                            onClick = onProvisionWorkProfile,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Work Profile")
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Arm Anti-Theft (SIM + Dead-Man + Remote)")
                        Switch(checked = antiTheftState.isArmed, onCheckedChange = onToggleAntiTheftArmed)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Quick-Settings Guard (Block Airplane/Data)")
                        Switch(
                            checked = antiTheftState.quickSettingsGuardEnabled,
                            onCheckedChange = onToggleQuickSettingsGuard
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onCaptureSimBaseline, modifier = Modifier.weight(1f)) {
                            Text("Lock SIM ID")
                        }
                        OutlinedButton(onClick = onCheckSimTamper, modifier = Modifier.weight(1f)) {
                            Text("Check SIM")
                        }
                        OutlinedButton(onClick = onOwnerCheckIn, modifier = Modifier.weight(1f)) {
                            Text("Check-In")
                        }
                    }

                    OutlinedTextField(
                        value = relayUrl,
                        onValueChange = { relayUrl = it },
                        label = { Text("Secondary Device Command Relay URL (HTTPS)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = deadManHours,
                            onValueChange = { deadManHours = it.filter(Char::isDigit) },
                            label = { Text("Dead-Man Hours") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(onClick = {
                            onUpdateRelayAndDeadMan(
                                relayUrl,
                                deadManHours.toIntOrNull()?.coerceIn(1, 720) ?: 72
                            )
                        }) {
                            Text("Save Guard")
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "HMAC Key: ${hmacSecret.take(12)}...",
                            fontFamily = MonoFontFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = CyanPrimary
                        )
                        OutlinedButton(onClick = {
                            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cb.setPrimaryClip(ClipData.newPlainText("ClawOS HMAC Secret", hmacSecret))
                            Toast.makeText(context, "HMAC secret copied for paired device", Toast.LENGTH_SHORT).show()
                        }) {
                            Icon(Icons.Default.ContentCopy, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Copy Secret")
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                val json = onCreateSignedJson("PING")
                                signedCmdPreview = json
                                onTestSignedCommand(json)
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Test HMAC Ping")
                        }
                        OutlinedButton(
                            onClick = {
                                val json = onCreateSignedJson("LOCK")
                                signedCmdPreview = json
                                onTestSignedCommand(json)
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Test Remote Lock")
                        }
                    }
                    if (signedCmdPreview.isNotBlank()) {
                        Text(
                            text = signedCmdPreview,
                            fontFamily = MonoFontFamily,
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }
        }
    }
}
