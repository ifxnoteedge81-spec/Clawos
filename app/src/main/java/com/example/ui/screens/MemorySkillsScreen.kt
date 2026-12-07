package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import com.example.memory.MemoryFilesSnapshot
import com.example.memory.OwnerIdentityTile
import com.example.skills.SkillPlaybook
import com.example.ui.theme.AmberSecondary
import com.example.ui.theme.CyanPrimary
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.MonoFontFamily

@Composable
fun MemorySkillsScreen(
    snapshot: MemoryFilesSnapshot,
    skills: List<SkillPlaybook>,
    identityTiles: List<OwnerIdentityTile>,
    identityBusy: Boolean,
    identityStatus: String,
    voiceSamplesCount: Int,
    voicePartsCount: Int = 0,
    isBatchImportingVoice: Boolean = false,
    voiceImportProgress: String = "",
    faceSamplesCount: Int,
    onPickVoiceAudioFile: () -> Unit,
    onPickFaceEnrollPhoto: () -> Unit,
    onPickPersonalDocumentFile: (String?) -> Unit,
    onAddManualIdentityTile: (String, String, String) -> Unit,
    onDeleteIdentityTile: (String) -> Unit,
    onScanPhoneIntoMemory: () -> Unit,
    onSaveMarkdown: (String, String) -> Unit,
    onCompactHistory: () -> Unit,
    onSaveSkill: (String, String) -> Unit,
    onTriggerExportBackup: (String) -> Unit,
    onTriggerImportBackup: (String) -> Unit
) {
    val fileTabs = listOf("OWNER_DOSSIER.md", "USER.md", "MEMORY.md", "SOUL.md", "ROUTINES.json", "HISTORY.jsonl", "ACTIVITY_LOG.jsonl")
    var selectedFile by remember { mutableStateOf("OWNER_DOSSIER.md") }
    var editorText by remember(selectedFile, snapshot) {
        mutableStateOf(
            when (selectedFile) {
                "OWNER_DOSSIER.md" -> snapshot.dossierMd
                "SOUL.md" -> snapshot.soulMd
                "USER.md" -> snapshot.userMd
                "MEMORY.md" -> snapshot.memoryMd
                "ROUTINES.json" -> snapshot.routinesJson
                "HISTORY.jsonl" -> snapshot.historyTail.ifBlank { "(No session turns yet)" }
                else -> snapshot.activityTail.ifBlank { "(No activity logs yet)" }
            }
        )
    }

    var editingSkill by remember { mutableStateOf<SkillPlaybook?>(null) }
    var skillDraftText by remember { mutableStateOf("") }
    var showBackupDialog by remember { mutableStateOf<Boolean?>(null) }
    var backupPassphrase by remember { mutableStateOf("") }
    var showAddTileDialog by remember { mutableStateOf(false) }
    var newTileTitle by remember { mutableStateOf("") }
    var newTileCategory by remember { mutableStateOf("BIO") }
    var newTileBody by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text(
                text = "OpenClaw Memory & Skills",
                style = MaterialTheme.typography.headlineMedium,
                color = CyanPrimary
            )
            Text(
                text = "Markdown state, JSONL transcripts (${snapshot.historyLineCount} lines), lazy SKILL.md playbooks, and AES-GCM encrypted ZIP backup.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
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
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Owner Identity Vault & Phone Scanner",
                                style = MaterialTheme.typography.titleMedium,
                                color = CyanPrimary
                            )
                            Text(
                                text = "Voice: $voicePartsCount parts ($voiceSamplesCount seg) • Face: $faceSamplesCount • Tiles: ${identityTiles.size}",
                                fontFamily = MonoFontFamily,
                                style = MaterialTheme.typography.labelSmall,
                                color = EmeraldSuccess
                            )
                        }
                        if (identityBusy || isBatchImportingVoice) {
                            CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                        }
                    }
                    Text(
                        text = if (isBatchImportingVoice && voiceImportProgress.isNotBlank()) voiceImportProgress else identityStatus,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = onPickVoiceAudioFile,
                            enabled = !identityBusy && !isBatchImportingVoice,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("mem_upload_voice_button")
                        ) {
                            Icon(Icons.Default.AudioFile, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Voice (5-10+)")
                        }
                        Button(
                            onClick = onPickFaceEnrollPhoto,
                            enabled = !identityBusy,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("mem_upload_photo_button")
                        ) {
                            Icon(Icons.Default.Face, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("My Photo")
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { onPickPersonalDocumentFile(null) },
                            enabled = !identityBusy,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("mem_upload_doc_button")
                        ) {
                            Icon(Icons.Default.Description, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Upload File/PDF")
                        }
                        OutlinedButton(
                            onClick = onScanPhoneIntoMemory,
                            enabled = !identityBusy,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("mem_scan_phone_button")
                        ) {
                            Icon(Icons.Default.PhoneAndroid, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Scan Phone")
                        }
                    }
                    OutlinedButton(
                        onClick = { showAddTileDialog = true },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("add_custom_tile_button")
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Add Personal Detail Tile (Bio / Work / Family / Notes)")
                    }
                }
            }
        }

        if (identityTiles.isNotEmpty()) {
            item {
                Text(
                    text = "Saved Identity Tiles (${identityTiles.size})",
                    style = MaterialTheme.typography.titleMedium,
                    color = AmberSecondary
                )
            }
            items(identityTiles, key = { it.id }) { tile ->
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Surface(
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    shape = MaterialTheme.shapes.small
                                ) {
                                    Text(
                                        text = tile.category,
                                        fontFamily = MonoFontFamily,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = CyanPrimary,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                                Text(
                                    text = tile.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            IconButton(onClick = { onDeleteIdentityTile(tile.id) }) {
                                Icon(Icons.Default.Delete, contentDescription = "Delete tile")
                            }
                        }
                        Text(
                            text = tile.summary.take(360),
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            text = "Source: ${tile.sourceLabel}",
                            fontFamily = MonoFontFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { showBackupDialog = true },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("export_backup_button")
                ) {
                    Text("Export Encrypted ZIP")
                }
                OutlinedButton(
                    onClick = { showBackupDialog = false },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("import_backup_button")
                ) {
                    Text("Restore Backup")
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                fileTabs.take(3).forEach { tab ->
                    FilterChip(
                        selected = selectedFile == tab,
                        onClick = { selectedFile = tab },
                        label = { Text(tab) }
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                fileTabs.drop(3).forEach { tab ->
                    FilterChip(
                        selected = selectedFile == tab,
                        onClick = { selectedFile = tab },
                        label = { Text(tab) }
                    )
                }
            }
        }

        item {
            val isEditable = selectedFile in listOf("OWNER_DOSSIER.md", "SOUL.md", "USER.md", "MEMORY.md", "ROUTINES.json")
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedTextField(
                        value = editorText,
                        onValueChange = { if (isEditable) editorText = it },
                        readOnly = !isEditable,
                        textStyle = TextStyle(fontFamily = MonoFontFamily, fontSize = 12.sp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 180.dp, max = 300.dp)
                            .testTag("memory_editor_field")
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (isEditable) {
                            Button(
                                onClick = { onSaveMarkdown(selectedFile, editorText) },
                                modifier = Modifier.testTag("save_markdown_button")
                            ) {
                                Text("Save $selectedFile")
                            }
                        }
                        OutlinedButton(
                            onClick = onCompactHistory,
                            modifier = Modifier.testTag("compact_history_button")
                        ) {
                            Text("Compact History")
                        }
                    }
                }
            }
        }

        item {
            Text(
                text = "Lazy-Loaded SKILL.md Playbooks (${skills.size})",
                style = MaterialTheme.typography.titleLarge,
                color = AmberSecondary
            )
        }

        items(skills, key = { it.id }) { skill ->
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(skill.title, style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = "Triggers: ${skill.triggers.joinToString(", ")}",
                        fontFamily = MonoFontFamily,
                        style = MaterialTheme.typography.labelSmall,
                        color = CyanPrimary
                    )
                    OutlinedButton(
                        onClick = {
                            editingSkill = skill
                            skillDraftText = skill.markdownContent
                        }
                    ) {
                        Text("Inspect / Edit SKILL.md")
                    }
                }
            }
        }
    }

    if (editingSkill != null) {
        val current = editingSkill!!
        AlertDialog(
            onDismissRequest = { editingSkill = null },
            title = { Text(current.title) },
            text = {
                OutlinedTextField(
                    value = skillDraftText,
                    onValueChange = { skillDraftText = it },
                    textStyle = TextStyle(fontFamily = MonoFontFamily, fontSize = 12.sp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 220.dp, max = 360.dp)
                )
            },
            confirmButton = {
                Button(onClick = {
                    onSaveSkill(current.id, skillDraftText)
                    editingSkill = null
                }) {
                    Text("Save SKILL.md")
                }
            },
            dismissButton = {
                TextButton(onClick = { editingSkill = null }) {
                    Text("Close")
                }
            }
        )
    }

    if (showBackupDialog != null) {
        val isExport = showBackupDialog == true
        AlertDialog(
            onDismissRequest = { showBackupDialog = null },
            title = { Text(if (isExport) "Encrypt & Export Vault Backup" else "Decrypt & Restore Backup") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (isExport) {
                            "Creates an AES-256-GCM encrypted ZIP of SOUL.md, USER.md, MEMORY.md, ROUTINES.json, SKILL.md, and owner profile."
                        } else {
                            "Enter the passphrase used when creating your encrypted ClawOS backup ZIP."
                        },
                        style = MaterialTheme.typography.bodyMedium
                    )
                    OutlinedTextField(
                        value = backupPassphrase,
                        onValueChange = { backupPassphrase = it },
                        label = { Text("Backup Passphrase (min 4 chars)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = backupPassphrase.length >= 4,
                    onClick = {
                        val pass = backupPassphrase
                        showBackupDialog = null
                        if (isExport) onTriggerExportBackup(pass) else onTriggerImportBackup(pass)
                    }
                ) {
                    Text(if (isExport) "Choose Destination" else "Choose Backup File")
                }
            },
            dismissButton = {
                TextButton(onClick = { showBackupDialog = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showAddTileDialog) {
        val cats = listOf("BIO", "WORK", "FAMILY", "ROUTINE", "PREFERENCE")
        AlertDialog(
            onDismissRequest = { showAddTileDialog = false },
            title = { Text("Add Personal Detail Tile") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        cats.take(3).forEach { cat ->
                            FilterChip(
                                selected = newTileCategory == cat,
                                onClick = { newTileCategory = cat },
                                label = { Text(cat) }
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        cats.drop(3).forEach { cat ->
                            FilterChip(
                                selected = newTileCategory == cat,
                                onClick = { newTileCategory = cat },
                                label = { Text(cat) }
                            )
                        }
                    }
                    OutlinedTextField(
                        value = newTileTitle,
                        onValueChange = { newTileTitle = it },
                        label = { Text("Tile Title (e.g. My Identity & Work)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = newTileBody,
                        onValueChange = { newTileBody = it },
                        label = { Text("Details you want ClawOS to always remember") },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = newTileBody.isNotBlank(),
                    onClick = {
                        onAddManualIdentityTile(
                            newTileTitle.ifBlank { "Owner $newTileCategory" },
                            newTileCategory,
                            newTileBody
                        )
                        newTileTitle = ""
                        newTileBody = ""
                        showAddTileDialog = false
                    }
                ) {
                    Text("Save Tile")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddTileDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}
