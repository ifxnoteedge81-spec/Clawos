package com.example.ui.screens

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.Settings
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccessibilityNew
import androidx.compose.material.icons.filled.BluetoothAudio
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.accessibility.AccessibilityStatus
import com.example.sensors.DeviceHealthSnapshot
import com.example.ui.theme.AmberSecondary
import com.example.ui.theme.CrimsonError
import com.example.ui.theme.CyanPrimary
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.MonoFontFamily
import com.example.vision.CameraVisionState
import com.example.voice.VoiceEngineState
import java.io.File

@Composable
fun OrgansScreen(
    voiceState: VoiceEngineState,
    accessibilityStatus: AccessibilityStatus,
    cameraState: CameraVisionState,
    health: DeviceHealthSnapshot,
    onEnrollVoice: (String) -> Unit,
    onPickVoiceAudioFile: () -> Unit,
    onVerifyVoice: () -> Unit,
    onClearVoiceprints: () -> Unit,
    onRemoveVoiceprintPart: (String) -> Unit,
    onToggleVoiceLock: (Boolean) -> Unit,
    onToggleHandsFreeWake: (Boolean) -> Unit,
    onToggleSilentAlwaysOn: (Boolean) -> Unit,
    onToggleContinuousVoice: (Boolean) -> Unit,
    onStartListening: (String) -> Unit,
    onStopVoice: () -> Unit,
    onConnectGeminiLive: () -> Unit,
    onDisconnectGeminiLive: () -> Unit,
    onEnablePocketLock: (Boolean) -> Unit,
    onDismissPopups: () -> Unit,
    onInspectUiTree: () -> String,
    onClickElement: (String) -> Unit,
    onOpenPlayStoreApp: (String) -> Unit,
    onBindCamera: (androidx.lifecycle.LifecycleOwner, PreviewView, Boolean) -> Unit,
    onOpenCameraRequested: () -> Boolean,
    onEnrollFace: () -> Unit,
    onPickFaceEnrollPhoto: () -> Unit,
    onPickFaceVerifyPhoto: () -> Unit,
    onClearFaces: () -> Unit,
    onVerifyFaceUnlock: () -> Unit,
    onTakeSelfieCountdown: () -> Unit,
    onPickVideoAnalyze: () -> Unit,
    onPickVideoTrimMedia3: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var showCameraPreview by remember { mutableStateOf(false) }
    var useFrontCamera by remember { mutableStateOf(true) }
    var targetUiLabel by remember { mutableStateOf("") }
    var playStoreQuery by remember { mutableStateOf("CapCut") }
    var uiTreeOutput by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text(
                text = "Voice, UI Eye & Camera Organs",
                style = MaterialTheme.typography.headlineMedium,
                color = CyanPrimary
            )
            Text(
                text = "3-Layer AI ENC Voice Lock, Zero-Screenshot UI Hands, Pocket Touch-Lock, CameraX ML Kit Face, & Media3.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // 1. Voice Engine & 3-Layer ENC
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
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Default.BluetoothAudio, contentDescription = null, tint = CyanPrimary)
                        Text("3-Layer ENC & Owner Voice Lock", style = MaterialTheme.typography.titleMedium)
                    }
                    Text(
                        text = "Audio: ${if (voiceState.bluetoothScoConnected) "Bluetooth" else "Phone Mic & Speaker"} | " +
                            "Wake: ${
                                when {
                                    voiceState.micYieldedForExternalApp -> "YIELDED (External App/Web)"
                                    voiceState.micYieldedForCall -> "YIELDED (Call)"
                                    voiceState.isWakeMonitorActive -> "SILENT ACTIVE"
                                    voiceState.handsFreeWakeEnabled -> "Standby"
                                    else -> "OFF"
                                }
                            } | Parts: ${voiceState.voiceprintParts.size} (${voiceState.enrolledSamplesCount} seg)",
                        fontFamily = MonoFontFamily,
                        style = MaterialTheme.typography.labelSmall,
                        color = when {
                            voiceState.micYieldedForExternalApp -> AmberSecondary
                            voiceState.isWakeMonitorActive -> EmeraldSuccess
                            else -> CyanPrimary
                        }
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val encText = if (voiceState.hardwareNsAvailable || voiceState.hardwareAecAvailable) {
                            "HW+DSP ENC"
                        } else {
                            "DSP ENC"
                        }
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = encText,
                                fontFamily = MonoFontFamily,
                                style = MaterialTheme.typography.labelSmall,
                                color = EmeraldSuccess,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                        if (voiceState.silentAlwaysOn) {
                            Surface(
                                color = MaterialTheme.colorScheme.tertiaryContainer,
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    text = "ZERO BEEPS",
                                    fontFamily = MonoFontFamily,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = CyanPrimary,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        if (voiceState.lastMatchConfidence > 0f) {
                            Surface(
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    text = "Match ${(voiceState.lastMatchConfidence * 100).toInt()}%",
                                    fontFamily = MonoFontFamily,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = AmberSecondary,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    Text(
                        text = voiceState.lastStatus,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (voiceState.lastVoiceLockPassed == false) CrimsonError else MaterialTheme.colorScheme.onSurface
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Always-On Wake + Auto External Mic Yield")
                            Text(
                                text = "Automatically pauses when other apps/websites use mic and resumes on exit",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = voiceState.handsFreeWakeEnabled,
                            onCheckedChange = onToggleHandsFreeWake
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Silent Mode (Zero Beeps & No Silencing)")
                            Text(
                                text = "Never ducks/silences phone audio or plays chime tones",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = voiceState.silentAlwaysOn,
                            onCheckedChange = onToggleSilentAlwaysOn
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Continuous Hands-Free Conversation")
                            Text(
                                text = "Auto re-listens after replying so you never tap Mic twice",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = voiceState.continuousConversationEnabled,
                            onCheckedChange = onToggleContinuousVoice
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Enforce 100% Owner Voice Lock")
                        Switch(
                            checked = voiceState.voiceLockEnabled,
                            onCheckedChange = onToggleVoiceLock
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { onEnrollVoice("Normal") },
                            enabled = !voiceState.isRecordingVoiceprint && !voiceState.isBatchImporting,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("enroll_voice_button")
                        ) {
                            Text("Enroll 3s")
                        }
                        OutlinedButton(
                            onClick = onVerifyVoice,
                            enabled = !voiceState.isRecordingVoiceprint && !voiceState.isBatchImporting,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("verify_voice_button")
                        ) {
                            Text("Test Lock")
                        }
                        OutlinedButton(onClick = onClearVoiceprints) {
                            Text("Reset")
                        }
                    }
                    OutlinedButton(
                        onClick = onPickVoiceAudioFile,
                        enabled = !voiceState.isRecordingVoiceprint && !voiceState.isBatchImporting,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("upload_voice_audio_button")
                    ) {
                        Text("Upload Multi-Part Voice (Select 5, 7, 10+ Clips)")
                    }
                    if (voiceState.isBatchImporting) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        if (voiceState.importProgressLabel.isNotBlank()) {
                            Text(
                                text = voiceState.importProgressLabel,
                                fontFamily = MonoFontFamily,
                                style = MaterialTheme.typography.labelSmall,
                                color = CyanPrimary
                            )
                        }
                    }
                    if (voiceState.voiceprintParts.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "Enrolled Voice Parts (${voiceState.voiceprintParts.size})",
                                style = MaterialTheme.typography.labelMedium,
                                color = AmberSecondary
                            )
                            voiceState.voiceprintParts.forEach { part ->
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = 10.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = part.label,
                                                style = MaterialTheme.typography.labelMedium
                                            )
                                            Text(
                                                text = "${part.durationSec}s • ${part.segmentCount} segments",
                                                fontFamily = MonoFontFamily,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        IconButton(onClick = { onRemoveVoiceprintPart(part.id) }) {
                                            Icon(
                                                imageVector = Icons.Default.Delete,
                                                contentDescription = "Remove voice part",
                                                tint = CrimsonError
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { onStartListening("bn-BD") },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("listen_banglish_button")
                        ) {
                            Icon(Icons.Default.Mic, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Listen (BN/EN)")
                        }
                        Button(
                            onClick = onStopVoice,
                            colors = ButtonDefaults.buttonColors(containerColor = CrimsonError),
                            modifier = Modifier.testTag("stop_voice_button")
                        ) {
                            Icon(Icons.Default.Stop, contentDescription = "Stop voice")
                            Spacer(Modifier.width(4.dp))
                            Text("STOP / থামো")
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                if (voiceState.geminiLiveConnected) onDisconnectGeminiLive() else onConnectGeminiLive()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                if (voiceState.geminiLiveConnected) "Disconnect Gemini Live WS"
                                else "Connect Gemini Live WebSocket"
                            )
                        }
                    }
                }
            }
        }

        // 2. UI Eye, Hands & Pocket Touch-Lock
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
                            Icon(Icons.Default.AccessibilityNew, contentDescription = null, tint = CyanPrimary)
                            Text("UI Eye, Hands & Pocket Lock", style = MaterialTheme.typography.titleMedium)
                        }
                        Text(
                            text = if (accessibilityStatus.isServiceConnected) "ACTIVE" else "OFF",
                            fontFamily = MonoFontFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (accessibilityStatus.isServiceConnected) EmeraldSuccess else AmberSecondary
                        )
                    }
                    Text(
                        text = "PrivacyGuard: ${if (accessibilityStatus.privacyBlinded) "BLINDED (${accessibilityStatus.activePackage})" else "Clear"} | ${accessibilityStatus.lastActionNote}",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (!accessibilityStatus.isServiceConnected) {
                        Button(
                            onClick = {
                                context.startActivity(
                                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("open_accessibility_settings_button")
                        ) {
                            Text("Enable ClawOS Accessibility Service")
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { onEnablePocketLock(false) },
                            enabled = accessibilityStatus.isServiceConnected,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("pocket_lock_button")
                        ) {
                            Icon(Icons.Default.Lock, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Pocket Lock")
                        }
                        OutlinedButton(
                            onClick = { onEnablePocketLock(true) },
                            enabled = accessibilityStatus.isServiceConnected,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("OLED Idle Lock")
                        }
                    }
                    Text(
                        text = "Fail-Safe Unlock: Press Vol+ -> Vol- -> Vol+ within 2s, or verify Owner Face below.",
                        style = MaterialTheme.typography.labelSmall,
                        color = AmberSecondary
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = onDismissPopups,
                            enabled = accessibilityStatus.isServiceConnected,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Dismiss Popups")
                        }
                        OutlinedButton(
                            onClick = { uiTreeOutput = onInspectUiTree() },
                            enabled = accessibilityStatus.isServiceConnected,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Read UI Tree")
                        }
                    }
                    if (uiTreeOutput.isNotBlank()) {
                        Text(
                            text = uiTreeOutput.take(600),
                            fontFamily = MonoFontFamily,
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = targetUiLabel,
                            onValueChange = { targetUiLabel = it },
                            label = { Text("Self-Healing Tap Label") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            enabled = accessibilityStatus.isServiceConnected && targetUiLabel.isNotBlank(),
                            onClick = { onClickElement(targetUiLabel) }
                        ) {
                            Text("Tap")
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = playStoreQuery,
                            onValueChange = { playStoreQuery = it },
                            label = { Text("Play Store App Installer") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedButton(
                            enabled = playStoreQuery.isNotBlank(),
                            onClick = { onOpenPlayStoreApp(playStoreQuery) }
                        ) {
                            Text("Install")
                        }
                    }
                }
            }
        }

        // 3. CameraX, ML Kit Face & Media3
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
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Default.CameraAlt, contentDescription = null, tint = CyanPrimary)
                        Text("CameraX, ML Kit Face & Media3", style = MaterialTheme.typography.titleMedium)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val avatarBmp = remember(cameraState.ownerAvatarPath) {
                            val p = cameraState.ownerAvatarPath
                            if (p.isNotBlank() && File(p).exists()) {
                                runCatching { BitmapFactory.decodeFile(p)?.asImageBitmap() }.getOrNull()
                            } else null
                        }
                        if (avatarBmp != null) {
                            Image(
                                bitmap = avatarBmp,
                                contentDescription = "Enrolled Owner Photo",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .border(1.dp, CyanPrimary, RoundedCornerShape(10.dp))
                                    .width(56.dp)
                                    .height(56.dp)
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Owner Face: ${if (cameraState.ownerFaceEnrolled) "Enrolled (${cameraState.enrolledFacesCount} samples)" else "Not Enrolled"}",
                                style = MaterialTheme.typography.titleSmall,
                                color = if (cameraState.ownerFaceEnrolled) EmeraldSuccess else AmberSecondary
                            )
                            Text(
                                text = if (health.pauseHeavyMediaTasks) "PAUSED (<15% Battery)" else cameraState.lastStatus,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (health.pauseHeavyMediaTasks) CrimsonError else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = onPickFaceEnrollPhoto,
                            enabled = !cameraState.isProcessingMedia,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("upload_owner_photo_button")
                        ) {
                            Text("Upload Owner Photo")
                        }
                        OutlinedButton(
                            onClick = onPickFaceVerifyPhoto,
                            enabled = !cameraState.isProcessingMedia && cameraState.ownerFaceEnrolled,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Test Photo")
                        }
                        if (cameraState.ownerFaceEnrolled) {
                            OutlinedButton(onClick = onClearFaces) {
                                Text("Clear")
                            }
                        }
                    }
                    if (cameraState.selfieCountdown != null) {
                        Text(
                            text = "Selfie in ${cameraState.selfieCountdown}...",
                            style = MaterialTheme.typography.headlineMedium,
                            color = AmberSecondary
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                if (showCameraPreview) {
                                    showCameraPreview = false
                                } else if (onOpenCameraRequested()) {
                                    showCameraPreview = true
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("toggle_camerax_button")
                        ) {
                            Text(if (showCameraPreview) "Close CameraX" else "Open CameraX")
                        }
                        OutlinedButton(
                            onClick = { useFrontCamera = !useFrontCamera },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (useFrontCamera) "Front Cam" else "Rear Cam")
                        }
                    }

                    if (showCameraPreview) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(220.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
                        ) {
                            AndroidView(
                                factory = { ctx ->
                                    PreviewView(ctx).also { previewView ->
                                        onBindCamera(lifecycleOwner, previewView, useFrontCamera)
                                    }
                                },
                                update = { previewView ->
                                    onBindCamera(lifecycleOwner, previewView, useFrontCamera)
                                },
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = onEnrollFace,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Face, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("Enroll Face")
                            }
                            OutlinedButton(
                                onClick = onVerifyFaceUnlock,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Face Unlock")
                            }
                            OutlinedButton(
                                onClick = onTakeSelfieCountdown,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Selfie 3s")
                            }
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = onPickVideoAnalyze,
                            enabled = !cameraState.isProcessingMedia && !health.pauseHeavyMediaTasks,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Movie, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text(".mp4 AI Tags")
                        }
                        OutlinedButton(
                            onClick = onPickVideoTrimMedia3,
                            enabled = !cameraState.isProcessingMedia && !health.pauseHeavyMediaTasks,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Media3 15s Trim")
                        }
                    }

                    if (cameraState.lastVideoAnalysis.isNotBlank()) {
                        Text(
                            text = cameraState.lastVideoAnalysis,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            }
        }
    }
}
