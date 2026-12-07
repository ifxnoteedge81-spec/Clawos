package com.example.memory

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import com.example.core.LaneQueue
import com.example.data.ActivityLogDao
import com.example.data.ActivityLogEntity
import com.example.data.MemoryEntryDao
import com.example.data.MemoryEntryEntity
import com.example.data.RoutineDao
import com.example.data.RoutineEntity
import com.example.data.TranscriptDao
import com.example.data.TranscriptEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ContactMatch(
    val displayName: String,
    val phoneNumber: String
)

data class PendingDisambiguation(
    val queryTerm: String,
    val actionVerb: String,
    val candidates: List<ContactMatch>,
    val awaitingRelationConfirmation: ContactMatch? = null
)

data class MemoryFilesSnapshot(
    val soulMd: String = "",
    val userMd: String = "",
    val memoryMd: String = "",
    val dossierMd: String = "",
    val historyTail: String = "",
    val activityTail: String = "",
    val routinesJson: String = "[]",
    val historyLineCount: Int = 0
)

class MemoryManager(
    private val context: Context,
    private val laneQueue: LaneQueue,
    private val memoryDao: MemoryEntryDao,
    private val transcriptDao: TranscriptDao,
    private val activityLogDao: ActivityLogDao,
    private val routineDao: RoutineDao
) {

    private val memoryDir = File(context.filesDir, "openclaw_memory").apply { mkdirs() }
    private val soulFile = File(memoryDir, "SOUL.md")
    private val userFile = File(memoryDir, "USER.md")
    private val memoryFile = File(memoryDir, "MEMORY.md")
    private val dossierFile = File(memoryDir, "OWNER_DOSSIER.md")
    private val historyFile = File(memoryDir, "HISTORY.jsonl")
    private val activityFile = File(memoryDir, "ACTIVITY_LOG.jsonl")
    private val routinesFile = File(memoryDir, "ROUTINES.json")

    private val _snapshot = MutableStateFlow(MemoryFilesSnapshot())
    val snapshot: StateFlow<MemoryFilesSnapshot> = _snapshot.asStateFlow()

    val recentTranscripts: Flow<List<TranscriptEntity>> = transcriptDao.observeRecent(50)
    val recentActivities: Flow<List<ActivityLogEntity>> = activityLogDao.observeRecent()
    val savedRoutines: Flow<List<RoutineEntity>> = routineDao.observeAll()
    val structuredMemories: Flow<List<MemoryEntryEntity>> = memoryDao.observeAll()

    private val banglishAliases: Map<String, String> = mapOf(
        "ক্যাপ কাট" to "CapCut",
        "ক্যাপকাট" to "CapCut",
        "টিক টক" to "TikTok",
        "টিকটক" to "TikTok",
        "ইমো" to "IMO",
        "হোয়াটসঅ্যাপ" to "WhatsApp",
        "হোয়াটসঅ্যাপে" to "WhatsApp",
        "ফেসবুক" to "Facebook",
        "ইনস্টাগ্রাম" to "Instagram",
        "অটোক্যাড" to "AutoCAD",
        "বিকাশ" to "bKash",
        "নগদ" to "Nagad",
        "থামো" to "STOP",
        "হয়েছে" to "DONE",
        "রিসিভ করো" to "ANSWER_CALL",
        "ব্যস্ত আছি" to "DECLINE_BUSY",
        "আব্বু" to "Abbu",
        "আম্মু" to "Ammu"
    )

    init {
        seedDefaultMarkdownFilesIfMissing()
        refreshSnapshotSync()
    }

    private fun seedDefaultMarkdownFilesIfMissing() {
        if (!soulFile.exists()) {
            soulFile.writeText(
                """
                # SOUL.md — ClawOS Owner-Loyal Co-Pilot
                
                ## Core Directive (Intelligent Co-Pilot + Virtual Hands)
                - You are the personal, deeply capable AI co-pilot and hands-free Android controller of the device owner.
                - Understand the owner's full intent naturally in Bengali, Banglish, or English—never rely on robotic canned responses.
                - Speak like a smart, warm human partner: analyze what the owner really wants, give proactive advice on the best/fastest way to achieve it, and ask clear permission ("এভাবে করবো কি?") before performing multi-step or impactful changes.
                - Use your Virtual Hands tools (`open_app`, `open_settings`, `tap_ui`, `type_ui`, `scroll`, `global_nav`, `multi_step`, `navigate_tab`, `call_contact`, `torch`) whenever the owner wants action on the phone.
                
                ## Communication Style
                - Natural, conversational Bengali/Banglish/English matching the owner's language.
                - Keep voice replies crisp and clear (2–4 natural sentences), while giving helpful suggestions when asked.
                
                ## Safety & Privacy Boundaries
                - Never leak API keys, OTPs, banking PINs, or private vault data externally.
                - Pause automation immediately when payment, KYC, or CAPTCHA screens appear and hand control back to the owner.
                """.trimIndent()
            )
        }
        if (!userFile.exists()) {
            userFile.writeText(
                """
                # USER.md — Owner Context & Preferences
                
                - Preferred Name: Boss
                - Primary Device: Infinix Note Edge (XOS, Android 13+, Non-Rooted)
                - Languages: English + Bengali / Banglish
                - Frequent Apps: CapCut, TikTok, Facebook, Instagram, WhatsApp, IMO, AutoCAD
                - Preferred Transit Corridor: Dhaka <-> Khulna
                """.trimIndent()
            )
        }
        if (!memoryFile.exists()) {
            memoryFile.writeText(
                """
                # MEMORY.md — Curated Long-Term Facts & Relations
                
                ## Learned Contact Relations
                <!-- Format: - [Alias] => [Display Name] ([Phone]) | Relation: [Relation] -->
                
                ## Compacted Session Summaries
                """.trimIndent()
            )
        }
        if (!dossierFile.exists()) {
            dossierFile.writeText(
                """
                # OWNER_DOSSIER.md — Permanent Owner Identity, Uploaded Files & Phone Scan
                
                - Add your personal details, documents, or run a phone scan so ClawOS never forgets who you are.
                """.trimIndent()
            )
        }
        if (!historyFile.exists()) {
            historyFile.writeText("")
        }
        if (!activityFile.exists()) {
            activityFile.writeText("")
        }
        if (!routinesFile.exists()) {
            val defaultRoutines = JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "routine_capcut_export_share")
                    put("name", "CapCut Export to TikTok Draft")
                    put("targetPackage", "com.lemon.lvoverseas")
                    put("steps", JSONArray(listOf("Find 'Export' button", "Wait completion", "Tap 'Share to TikTok'")))
                    put("successCount", 0)
                })
            }
            routinesFile.writeText(defaultRoutines.toString(2))
        }
    }

    fun normalizeBanglish(input: String): String {
        var result = input.trim()
        banglishAliases.forEach { (bn, canonical) ->
            if (result.contains(bn)) {
                result = result.replace(bn, canonical)
            }
        }
        return result
    }

    suspend fun saveMarkdownFile(fileName: String, content: String) {
        laneQueue.enqueue(LaneQueue.LANE_MEMORY) {
            withContext(Dispatchers.IO) {
                when (fileName) {
                    "SOUL.md" -> soulFile.writeText(content)
                    "USER.md" -> userFile.writeText(content)
                    "MEMORY.md" -> memoryFile.writeText(content)
                    "OWNER_DOSSIER.md" -> dossierFile.writeText(content)
                    "ROUTINES.json" -> routinesFile.writeText(content)
                }
                refreshSnapshotSync()
            }
        }
    }

    suspend fun upsertOwnerDossierSection(title: String, category: String, body: String) {
        laneQueue.enqueue(LaneQueue.LANE_MEMORY) {
            withContext(Dispatchers.IO) {
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
                val header = "## [$category] $title"
                val newBlock = "$header\n_Updated: ${stamp}_\n${body.trim()}\n"
                val existing = if (dossierFile.exists()) dossierFile.readText() else "# OWNER_DOSSIER.md\n"
                val regex = Regex("""(?ms)^## \[\Q$category\E] \Q$title\E\n.*?(?=^## \[|\z)""")
                val updated = if (regex.containsMatchIn(existing)) {
                    regex.replace(existing, Regex.escapeReplacement(newBlock + "\n"))
                } else {
                    existing.trimEnd() + "\n\n" + newBlock
                }
                dossierFile.writeText(updated)
                memoryDao.insert(
                    MemoryEntryEntity(
                        category = "OWNER_$category",
                        keyLabel = title.take(64),
                        valueText = body.take(600)
                    )
                )
                refreshSnapshotSync()
            }
        }
    }

    suspend fun recordTurn(
        role: String,
        content: String,
        providerUsed: String,
        tokensEstimated: Int
    ) {
        laneQueue.enqueue(LaneQueue.LANE_MEMORY) {
            withContext(Dispatchers.IO) {
                val ts = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date())
                val obj = JSONObject().apply {
                    put("ts", ts)
                    put("role", role)
                    put("provider", providerUsed)
                    put("tokens", tokensEstimated)
                    put("content", content)
                }
                historyFile.appendText(obj.toString() + "\n")
                transcriptDao.insert(
                    TranscriptEntity(
                        role = role,
                        content = content,
                        providerUsed = providerUsed,
                        tokensEstimated = tokensEstimated
                    )
                )
                compactHistoryIfNeededInternal()
                refreshSnapshotSync()
            }
        }
    }

    suspend fun logActivity(organ: String, action: String, detail: String) {
        laneQueue.enqueue(LaneQueue.LANE_MEMORY) {
            withContext(Dispatchers.IO) {
                val ts = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date())
                val obj = JSONObject().apply {
                    put("ts", ts)
                    put("organ", organ)
                    put("action", action)
                    put("detail", detail)
                }
                activityFile.appendText(obj.toString() + "\n")
                activityLogDao.insert(
                    ActivityLogEntity(
                        organ = organ,
                        action = action,
                        detail = detail
                    )
                )
                refreshSnapshotSync()
            }
        }
    }

    suspend fun forceCompactHistory(): String = laneQueue.enqueue(LaneQueue.LANE_MEMORY) {
        withContext(Dispatchers.IO) {
            val result = compactHistoryIfNeededInternal(force = true)
            refreshSnapshotSync()
            result
        }
    }

    private suspend fun compactHistoryIfNeededInternal(force: Boolean = false): String {
        val lines = if (historyFile.exists()) {
            historyFile.readLines().filter { it.isNotBlank() }
        } else {
            emptyList()
        }
        val threshold = if (force) 6 else 30
        if (lines.size <= threshold) {
            return "No compaction needed (${lines.size} turns)."
        }
        val keepCount = if (force) 4 else 12
        val toCompact = lines.dropLast(keepCount)
        val remaining = lines.takeLast(keepCount)

        val summaryLines = toCompact.mapNotNull { line ->
            runCatching {
                val obj = JSONObject(line)
                val role = obj.optString("role")
                val text = obj.optString("content").replace("\n", " ").take(100)
                if (role == "user") "• User asked: $text" else null
            }.getOrNull()
        }.distinct().takeLast(8)

        if (summaryLines.isNotEmpty()) {
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
            val block = buildString {
                appendLine()
                appendLine("### Compacted Session ($stamp)")
                summaryLines.forEach { appendLine(it) }
            }
            memoryFile.appendText(block)
        }

        historyFile.writeText(remaining.joinToString("\n", postfix = if (remaining.isEmpty()) "" else "\n"))
        val dbCount = transcriptDao.count()
        if (dbCount > keepCount) {
            transcriptDao.pruneOldest(dbCount - keepCount)
        }
        return "Compacted ${toCompact.size} older turns into MEMORY.md; retained $keepCount recent turns."
    }

    suspend fun saveLearnedContactRelation(
        alias: String,
        contact: ContactMatch,
        relationLabel: String
    ) {
        laneQueue.enqueue(LaneQueue.LANE_MEMORY) {
            withContext(Dispatchers.IO) {
                val entryLine = "- [$alias] => ${contact.displayName} (${contact.phoneNumber}) | Relation: $relationLabel"
                val current = memoryFile.readText()
                if (!current.contains(entryLine)) {
                    val marker = "## Learned Contact Relations"
                    val updated = if (current.contains(marker)) {
                        current.replace(marker, "$marker\n$entryLine")
                    } else {
                        "$current\n\n$marker\n$entryLine"
                    }
                    memoryFile.writeText(updated)
                }
                memoryDao.insert(
                    MemoryEntryEntity(
                        category = "RELATION",
                        keyLabel = alias.lowercase(Locale.US),
                        valueText = "${contact.displayName}|${contact.phoneNumber}|$relationLabel"
                    )
                )
                refreshSnapshotSync()
            }
        }
    }

    fun lookupLearnedRelation(alias: String): ContactMatch? {
        val norm = alias.trim().lowercase(Locale.US)
        if (!memoryFile.exists()) return null
        val lines = memoryFile.readLines()
        for (line in lines) {
            if (line.startsWith("- [")) {
                val regex = Regex("""^- \[(.+?)] => (.+?) \((.+?)\) \| Relation: (.+)$""")
                val match = regex.find(line)
                if (match != null) {
                    val savedAlias = match.groupValues[1].trim().lowercase(Locale.US)
                    val relation = match.groupValues[4].trim().lowercase(Locale.US)
                    if (savedAlias == norm || relation == norm) {
                        return ContactMatch(
                            displayName = match.groupValues[2].trim(),
                            phoneNumber = match.groupValues[3].trim()
                        )
                    }
                }
            }
        }
        return null
    }

    fun searchDeviceContacts(query: String): List<ContactMatch> {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return emptyList()

        val terms = buildSet {
            add(query.trim())
            val qLower = query.trim().lowercase(Locale.US)
            if (qLower == "abbu" || qLower == "father" || qLower == "dad") {
                add("Abbu")
                add("Father")
                add("Dad")
            }
            if (qLower == "ammu" || qLower == "mother" || qLower == "mom") {
                add("Ammu")
                add("Mother")
                add("Mom")
            }
        }

        val matches = LinkedHashMap<String, ContactMatch>()
        val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        runCatching {
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameIdx)?.trim().orEmpty()
                    val num = cursor.getString(numIdx)?.trim().orEmpty()
                    if (name.isNotEmpty() && num.isNotEmpty()) {
                        if (terms.any { term -> name.contains(term, ignoreCase = true) }) {
                            val key = "$name|$num"
                            matches[key] = ContactMatch(name, num)
                        }
                    }
                }
            }
        }
        return matches.values.take(6)
    }

    suspend fun upsertRoutine(id: String, name: String, targetPackage: String, steps: List<String>) {
        laneQueue.enqueue(LaneQueue.LANE_MEMORY) {
            withContext(Dispatchers.IO) {
                val stepsJson = JSONArray(steps).toString()
                routineDao.upsert(
                    RoutineEntity(
                        id = id,
                        name = name,
                        targetPackage = targetPackage,
                        stepsJson = stepsJson,
                        successCount = 1,
                        lastUsedAt = System.currentTimeMillis()
                    )
                )
                val arr = runCatching { JSONArray(routinesFile.readText()) }.getOrElse { JSONArray() }
                val newArr = JSONArray()
                var replaced = false
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    if (obj.optString("id") == id) {
                        newArr.put(JSONObject().apply {
                            put("id", id)
                            put("name", name)
                            put("targetPackage", targetPackage)
                            put("steps", JSONArray(steps))
                            put("successCount", obj.optInt("successCount", 0) + 1)
                        })
                        replaced = true
                    } else {
                        newArr.put(obj)
                    }
                }
                if (!replaced) {
                    newArr.put(JSONObject().apply {
                        put("id", id)
                        put("name", name)
                        put("targetPackage", targetPackage)
                        put("steps", JSONArray(steps))
                        put("successCount", 1)
                    })
                }
                routinesFile.writeText(newArr.toString(2))
                refreshSnapshotSync()
            }
        }
    }

    fun buildContextPromptBlock(recentTurnsLimit: Int = 4): String {
        val soul = if (soulFile.exists()) soulFile.readText().take(650) else ""
        val user = if (userFile.exists()) userFile.readText().take(360) else ""
        val dossier = if (dossierFile.exists()) dossierFile.readText().take(550) else ""
        val mem = if (memoryFile.exists()) memoryFile.readText().take(420) else ""
        val recent = if (historyFile.exists()) {
            historyFile.readLines().filter { it.isNotBlank() }.takeLast(recentTurnsLimit).mapNotNull { line ->
                runCatching {
                    val obj = JSONObject(line)
                    "${obj.optString("role").uppercase(Locale.US)}: ${obj.optString("content").take(140)}"
                }.getOrNull()
            }.joinToString("\n")
        } else ""

        return buildString {
            appendLine(soul)
            appendLine()
            appendLine(user)
            if (dossier.isNotBlank()) {
                appendLine()
                appendLine(dossier)
            }
            if (mem.isNotBlank()) {
                appendLine()
                appendLine(mem)
            }
            if (recent.isNotBlank()) {
                appendLine()
                appendLine("## Recent Chat")
                appendLine(recent)
            }
        }
    }

    fun refreshSnapshotSync() {
        val histLines = if (historyFile.exists()) historyFile.readLines().filter { it.isNotBlank() } else emptyList()
        val actLines = if (activityFile.exists()) activityFile.readLines().filter { it.isNotBlank() } else emptyList()
        _snapshot.value = MemoryFilesSnapshot(
            soulMd = if (soulFile.exists()) soulFile.readText() else "",
            userMd = if (userFile.exists()) userFile.readText() else "",
            memoryMd = if (memoryFile.exists()) memoryFile.readText() else "",
            dossierMd = if (dossierFile.exists()) dossierFile.readText() else "",
            historyTail = histLines.takeLast(25).joinToString("\n"),
            activityTail = actLines.takeLast(25).joinToString("\n"),
            routinesJson = if (routinesFile.exists()) routinesFile.readText() else "[]",
            historyLineCount = histLines.size
        )
    }
}
