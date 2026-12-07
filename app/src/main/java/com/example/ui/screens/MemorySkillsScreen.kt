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
import com.example.memory.MemoryFilesSnapshot
import com.example.skills.SkillPlaybook
import com.example.ui.theme.AmberSecondary
import com.example.ui.theme.CyanPrimary
import com.example.ui.theme.MonoFontFamily

@Composable
fun MemorySkillsScreen(
    snapshot: MemoryFilesSnapshot,
    skills: List<SkillPlaybook>,
    onSaveMarkdown: (String, String) -> Unit,
    onCompactHistory: () -> Unit,
    onSaveSkill: (String, String) -> Unit,
    onTriggerExportBackup: (String) -> Unit,
    onTriggerImportBackup: (String) -> Unit
) {
    val fileTabs = listOf("SOUL.md", "USER.md", "MEMORY.md", "ROUTINES.json", "HISTORY.jsonl", "ACTIVITY_LOG.jsonl")
    var selectedFile by remember { mutableStateOf("SOUL.md") }
    var editorText by remember(selectedFile, snapshot) {
        mutableStateOf(
            when (selectedFile) {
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
            val isEditable = selectedFile in listOf("SOUL.md", "USER.md", "MEMORY.md", "ROUTINES.json")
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
}
