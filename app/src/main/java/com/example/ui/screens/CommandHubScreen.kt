package com.example.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ai.LocalLlmState
import com.example.ai.NetworkStatus
import com.example.ai.PendingActionPlan
import com.example.core.OwnerVaultProfile
import com.example.data.TranscriptEntity
import com.example.memory.ContactMatch
import com.example.memory.PendingDisambiguation
import com.example.sensors.DeviceHealthSnapshot
import com.example.ui.theme.AmberSecondary
import com.example.ui.theme.CrimsonError
import com.example.ui.theme.CyanPrimary
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.MonoFontFamily
import com.example.voice.VoiceEngineState

@Composable
fun CommandHubScreen(
    profile: OwnerVaultProfile,
    dailyTokensUsed: Int,
    lastActiveRoute: String,
    networkStatus: NetworkStatus,
    health: DeviceHealthSnapshot,
    voiceState: VoiceEngineState,
    transcripts: List<TranscriptEntity>,
    isExecuting: Boolean,
    statusBanner: String?,
    pendingDisambiguation: PendingDisambiguation?,
    pendingActionPlan: PendingActionPlan?,
    mobileGuardPrompt: Pair<String, String>?,
    hasAnyApiKey: Boolean,
    localLlmState: LocalLlmState = LocalLlmState(),
    onSendCommand: (String, Boolean) -> Unit,
    onCancelCommand: () -> Unit,
    onStartVoiceInput: () -> Unit,
    onToggleContinuousVoice: (Boolean) -> Unit,
    onQuickEnrollVoice: () -> Unit,
    onConfirmActionPlan: () -> Unit,
    onDismissActionPlan: () -> Unit,
    onConfirmDisambiguation: (ContactMatch, String?) -> Unit,
    onDismissDisambiguation: () -> Unit,
    onDismissMobileGuard: () -> Unit,
    onClearBanner: () -> Unit,
    onNavigateToSettings: () -> Unit
) {
    var inputText by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    val orderedTranscripts = remember(transcripts) { transcripts.asReversed() }

    LaunchedEffect(orderedTranscripts.size) {
        if (orderedTranscripts.isNotEmpty()) {
            val headerItems = if (hasAnyApiKey) 4 else 5
            val lastIdx = headerItems + orderedTranscripts.size - 1
            listState.animateScrollToItem(lastIdx.coerceAtLeast(0))
        }
    }

    var selectedCandidate by remember(pendingDisambiguation) {
        mutableStateOf(pendingDisambiguation?.awaitingRelationConfirmation)
    }
    var relationLabel by remember(pendingDisambiguation) {
        mutableStateOf(pendingDisambiguation?.queryTerm ?: "")
    }
    var rememberRelation by remember(pendingDisambiguation) { mutableStateOf(true) }

    val quickCommands = listOf(
        "Battery status",
        "Flashlight on",
        "Flashlight off",
        "Call Abbu",
        "Set alarm 07:30",
        "Dhaka to Khulna bus fare"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(top = 12.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(148.dp)
                        .clip(MaterialTheme.shapes.large)
                        .border(
                            1.dp,
                            MaterialTheme.colorScheme.outline,
                            MaterialTheme.shapes.large
                        )
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.img_hero_clawos_1796592893548),
                        contentDescription = "ClawOS neural core banner",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    listOf(
                                        Color(0x55070B14),
                                        Color(0xDD070B14)
                                    )
                                )
                            )
                            .padding(16.dp)
                    ) {
                        Column(
                            modifier = Modifier.align(Alignment.BottomStart),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "CLAWOS GATEWAY",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = CyanPrimary
                                )
                                Surface(
                                    color = if (networkStatus.isOnline) {
                                        MaterialTheme.colorScheme.tertiaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    },
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            imageVector = if (networkStatus.isOnline) Icons.Default.Wifi else Icons.Default.WifiOff,
                                            contentDescription = "Network status",
                                            modifier = Modifier.size(14.dp),
                                            tint = if (networkStatus.isOnline) EmeraldSuccess else AmberSecondary
                                        )
                                        Text(
                                            text = when {
                                                profile.offlineModeForced -> "FORCED OFFLINE"
                                                networkStatus.isWifi -> "WI-FI"
                                                networkStatus.isCellular -> "CELLULAR"
                                                else -> "OFFLINE"
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (networkStatus.isOnline) EmeraldSuccess else AmberSecondary
                                        )
                                    }
                                }
                            }
                            val brainLabel = if (localLlmState.modelReady) {
                                "2B Local (${localLlmState.activeBackend})"
                            } else {
                                lastActiveRoute
                            }
                            Text(
                                text = "Owner: ${profile.ownerName} • $brainLabel",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }

            if (!hasAnyApiKey) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Bolt,
                                contentDescription = "API setup required",
                                tint = AmberSecondary
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Add a Free AI Key to Unlock Cloud Brain",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = AmberSecondary
                                )
                                Text(
                                    text = "Offline hardware/contact tools work immediately. Add Gemini, Groq, or OpenRouter key in Settings.",
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                            TextButton(
                                onClick = onNavigateToSettings,
                                modifier = Modifier.testTag("go_settings_api_button")
                            ) {
                                Text("Setup")
                            }
                        }
                    }
                }
            }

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
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "DAILY TOKEN BUDGET & GUARD",
                                style = MaterialTheme.typography.labelSmall,
                                color = CyanPrimary
                            )
                            Text(
                                text = "$dailyTokensUsed / ${profile.dailyTokenBudget}",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                        val progress = (dailyTokensUsed.toFloat() / profile.dailyTokenBudget.coerceAtLeast(1)).coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(4.dp)),
                            color = if (progress > 0.85f) AmberSecondary else CyanPrimary
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            TelemetryMiniChip(
                                icon = Icons.Default.BatteryChargingFull,
                                label = "${health.batteryPercent}% • ${String.format("%.1f", health.batteryTempC)}°C",
                                highlight = if (health.pauseHeavyMediaTasks || health.isThermalWarning) CrimsonError else EmeraldSuccess
                            )
                            TelemetryMiniChip(
                                icon = Icons.Default.Sensors,
                                label = if (health.isNearPocket) "POCKET NEAR" else "CLEAR",
                                highlight = if (health.isNearPocket) AmberSecondary else CyanPrimary
                            )
                            TelemetryMiniChip(
                                icon = Icons.Default.Explore,
                                label = "${health.compassAzimuthDeg}° ${health.compassCardinal}",
                                highlight = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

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
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        val lockReady = voiceState.voiceLockEnabled && voiceState.enrolledSamplesCount > 0
                        val voiceTint = when {
                            voiceState.micYieldedForExternalApp -> AmberSecondary
                            voiceState.lastVoiceLockPassed == false -> CrimsonError
                            voiceState.isListeningSpeech || voiceState.isConversationActive -> EmeraldSuccess
                            lockReady -> CyanPrimary
                            else -> AmberSecondary
                        }
                        Icon(
                            imageVector = Icons.Default.Mic,
                            contentDescription = "Owner voice lock status",
                            tint = voiceTint
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            val titleText = when {
                                voiceState.micYieldedForExternalApp -> "Mic Paused (External App/Web Active)"
                                voiceState.isBatchImporting -> "Importing Voice Clips..."
                                voiceState.isRecordingVoiceprint -> "Enrolling Owner Voice (Speak 3s)..."
                                voiceState.isListeningSpeech -> if (voiceState.isConversationActive) "Conversation Loop • Listening..." else "Listening..."
                                voiceState.isSpeaking -> "Speaking Reply..."
                                voiceState.voiceLockEnabled && voiceState.enrolledSamplesCount == 0 -> "Voice Lock Uncalibrated"
                                lockReady -> "Silent Lock ON (${voiceState.voiceprintParts.size} parts)"
                                else -> "Silent Standby • Open Mic"
                            }
                            Text(
                                text = titleText,
                                style = MaterialTheme.typography.titleSmall,
                                color = voiceTint
                            )
                            val confNote = if (voiceState.lastMatchConfidence > 0f) {
                                "Match ${(voiceState.lastMatchConfidence * 100).toInt()}% • "
                            } else ""
                            Text(
                                text = "$confNote${voiceState.lastStatus}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2
                            )
                        }
                        if (voiceState.enrolledSamplesCount == 0) {
                            OutlinedButton(
                                onClick = onQuickEnrollVoice,
                                enabled = !voiceState.isRecordingVoiceprint,
                                modifier = Modifier.testTag("quick_enroll_voice_button")
                            ) {
                                Text("Enroll 3s")
                            }
                        } else {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("Loop", style = MaterialTheme.typography.labelSmall)
                                Switch(
                                    checked = voiceState.continuousConversationEnabled,
                                    onCheckedChange = onToggleContinuousVoice
                                )
                            }
                        }
                    }
                }
            }

            item {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(quickCommands) { cmd ->
                        AssistChip(
                            onClick = { onSendCommand(cmd, false) },
                            label = { Text(cmd) },
                            modifier = Modifier.testTag("quick_chip_${cmd.lowercase().replace(" ", "_")}")
                        )
                    }
                }
            }

            if (transcripts.isEmpty()) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Bolt,
                                contentDescription = "Empty transcript",
                                tint = CyanPrimary,
                                modifier = Modifier.size(36.dp)
                            )
                            Text(
                                text = "OpenClaw Serial Lane Ready",
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                text = "Send an English or Banglish command below. Free-tier AI providers run first; local hardware & contact tools run with 0 tokens.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                items(orderedTranscripts, key = { it.id }) { turn ->
                    val isUser = turn.role == "user"
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = if (isUser) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            }
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = if (isUser) "OWNER" else turn.providerUsed.uppercase(),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (isUser) CyanPrimary else AmberSecondary
                                )
                                if (!isUser && turn.tokensEstimated > 0) {
                                    Text(
                                        text = "~${turn.tokensEstimated} tok",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            Text(
                                text = turn.content,
                                style = MaterialTheme.typography.bodyLarge
                            )
                        }
                    }
                }
            }
        }

        if (statusBanner != null) {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Shield,
                        contentDescription = "Status notice",
                        tint = CyanPrimary
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = statusBanner,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onClearBanner) {
                        Text("OK")
                    }
                }
            }
        }

        Surface(
            tonalElevation = 4.dp,
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    placeholder = { Text("Command ClawOS (EN / বাংলা / Banglish)...") },
                    singleLine = false,
                    maxLines = 3,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("command_input")
                )
                IconButton(
                    onClick = onStartVoiceInput,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("voice_input_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Mic,
                        contentDescription = "Voice command",
                        tint = EmeraldSuccess
                    )
                }
                if (isExecuting) {
                    Box(contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(36.dp),
                            strokeWidth = 2.5.dp
                        )
                        IconButton(
                            onClick = onCancelCommand,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("cancel_command_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Cancel running command",
                                tint = CrimsonError,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                } else {
                    IconButton(
                        onClick = {
                            val toSend = inputText.trim()
                            if (toSend.isNotEmpty()) {
                                inputText = ""
                                onSendCommand(toSend, false)
                            }
                        },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("send_command_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Send,
                            contentDescription = "Send command",
                            tint = CyanPrimary
                        )
                    }
                }
            }
        }
    }

    if (pendingDisambiguation != null) {
        AlertDialog(
            onDismissRequest = onDismissDisambiguation,
            title = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Default.Call, contentDescription = null, tint = CyanPrimary)
                    Text("Confirm Contact & Relation")
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Matching contacts for '${pendingDisambiguation.queryTerm}':",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    pendingDisambiguation.candidates.forEach { contact ->
                        val isChosen = selectedCandidate == contact
                        OutlinedButton(
                            onClick = { selectedCandidate = contact },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "${if (isChosen) "✓ " else ""}${contact.displayName} (${contact.phoneNumber})",
                                fontWeight = if (isChosen) FontWeight.Bold else FontWeight.Normal
                            )
                        }
                    }
                    if (selectedCandidate != null) {
                        OutlinedTextField(
                            value = relationLabel,
                            onValueChange = { relationLabel = it },
                            label = { Text("Save permanent relation in MEMORY.md") },
                            placeholder = { Text("e.g., Father, Boss, Sister") },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            androidx.compose.material3.Checkbox(
                                checked = rememberRelation,
                                onCheckedChange = { rememberRelation = it }
                            )
                            Text("Remember permanently for instant future calls")
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = selectedCandidate != null,
                    onClick = {
                        selectedCandidate?.let { contact ->
                            onConfirmDisambiguation(
                                contact,
                                if (rememberRelation) relationLabel.ifBlank { pendingDisambiguation.queryTerm } else null
                            )
                        }
                    }
                ) {
                    Text("Call Now")
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissDisambiguation) {
                    Text("Cancel")
                }
            }
        )
    }

    if (pendingActionPlan != null) {
        AlertDialog(
            onDismissRequest = onDismissActionPlan,
            title = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Default.Bolt, contentDescription = null, tint = CyanPrimary)
                    Text("Virtual Hands Permission")
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = pendingActionPlan.summary,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    pendingActionPlan.steps.forEachIndexed { idx, step ->
                        val detail = listOf(step.action, step.target, step.text, step.direction)
                            .filter { it.isNotBlank() }
                            .joinToString(" • ")
                        Text(
                            text = "${idx + 1}. $detail",
                            fontFamily = MonoFontFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = "Say 'হ্যাঁ / Yes' or tap Execute to proceed.",
                        style = MaterialTheme.typography.labelSmall,
                        color = EmeraldSuccess
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = onConfirmActionPlan,
                    modifier = Modifier.testTag("confirm_action_plan_button")
                ) {
                    Text("Execute")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = onDismissActionPlan,
                    modifier = Modifier.testTag("cancel_action_plan_button")
                ) {
                    Text("Cancel")
                }
            }
        )
    }

    if (mobileGuardPrompt != null) {
        AlertDialog(
            onDismissRequest = onDismissMobileGuard,
            title = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Default.Warning, contentDescription = null, tint = AmberSecondary)
                    Text("Mobile Data Guard")
                }
            },
            text = { Text(mobileGuardPrompt.second) },
            confirmButton = {
                Button(onClick = { onSendCommand(mobileGuardPrompt.first, true) }) {
                    Text("Send Anyway")
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissMobileGuard) {
                    Text("Wait for Wi-Fi")
                }
            }
        )
    }
}

@Composable
private fun TelemetryMiniChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    highlight: Color
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = highlight,
            modifier = Modifier.size(14.dp)
        )
        Text(
            text = label,
            fontFamily = MonoFontFamily,
            style = MaterialTheme.typography.labelSmall,
            color = highlight
        )
    }
}
