package com.example.memory

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import androidx.core.content.ContextCompat
import com.example.ai.AIRouterManager
import com.example.ai.DeviceActionEngine
import com.example.core.VaultManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

data class OwnerIdentityTile(
    val id: String,
    val title: String,
    val category: String,
    val summary: String,
    val sourceLabel: String,
    val createdAtMs: Long
)

class OwnerIdentityEngine(
    private val context: Context,
    private val vaultManager: VaultManager,
    private val memoryManager: MemoryManager,
    private val aiRouterManager: AIRouterManager
) {

    private val _tiles = MutableStateFlow(loadTiles())
    val tiles: StateFlow<List<OwnerIdentityTile>> = _tiles.asStateFlow()

    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()

    private val _lastStatus = MutableStateFlow("Upload personal files, photos, voice recordings, or scan phone into Virtual Memory.")
    val lastStatus: StateFlow<String> = _lastStatus.asStateFlow()

    suspend fun addManualDetailTile(
        title: String,
        category: String = "BIO",
        detailText: String
    ): Result<String> = runCatching {
        val cleanTitle = title.trim().ifBlank { "Owner Note" }
        val cleanBody = detailText.trim()
        require(cleanBody.isNotBlank()) { "Detail text cannot be empty." }

        _isBusy.value = true
        try {
            val tile = OwnerIdentityTile(
                id = "tile_${System.currentTimeMillis()}",
                title = cleanTitle,
                category = category,
                summary = cleanBody.take(1500),
                sourceLabel = "Manual Input",
                createdAtMs = System.currentTimeMillis()
            )
            saveNewOrUpdatedTile(tile)
            memoryManager.upsertOwnerDossierSection(cleanTitle, category, cleanBody.take(1500))
            memoryManager.logActivity("OwnerIdentity", "AddTile", "Saved manual tile '$cleanTitle'")
            val msg = "Saved '$cleanTitle' to ClawOS Virtual Memory."
            _lastStatus.value = msg
            msg
        } finally {
            _isBusy.value = false
        }
    }

    fun deleteTile(tileId: String) {
        val updated = _tiles.value.filterNot { it.id == tileId }
        persistTiles(updated)
        _lastStatus.value = "Removed tile from Vault index (edit OWNER_DOSSIER.md to remove markdown entry if needed)."
    }

    suspend fun importFileOrImageTile(
        uri: Uri,
        customTitle: String? = null
    ): Result<String> = runCatching {
        _isBusy.value = true
        _lastStatus.value = "Reading uploaded file for Virtual Memory..."
        try {
            val (fileName, mimeType) = withContext(Dispatchers.IO) { resolveDisplayNameAndMime(uri) }
            val title = customTitle?.trim()?.takeIf { it.isNotBlank() } ?: fileName

            val (category, extractedSummary) = when {
                mimeType.startsWith("image/") || fileName.endsWith(".jpg", true) ||
                    fileName.endsWith(".jpeg", true) || fileName.endsWith(".png", true) ||
                    fileName.endsWith(".webp", true) -> {
                    _lastStatus.value = "Analyzing uploaded image with AI Vision..."
                    val b64 = withContext(Dispatchers.IO) { encodeImageUriAsJpegBase64(uri) }
                        ?: error("Could not read image data.")
                    val prompt = "Extract all personal identity details, facts, text, bio, or context from this image about the device owner. Keep it concise, factual, and organized in bullet points."
                    val aiText = aiRouterManager.analyzeVisionBase64(prompt, b64, "image/jpeg")
                        .getOrElse { "Uploaded image '$fileName' stored (offline/Vision AI unavailable right now: ${it.message})." }
                    "PHOTO_DOC" to aiText.take(1600)
                }
                mimeType == "application/pdf" || fileName.endsWith(".pdf", true) -> {
                    _lastStatus.value = "Reading PDF pages for Virtual Memory..."
                    val pageB64 = withContext(Dispatchers.IO) { renderPdfFirstPageAsJpegBase64(uri) }
                    val extracted = if (pageB64 != null) {
                        val prompt = "Extract all useful personal profile details, skills, background, projects, or important facts about the owner from this PDF document page. Keep it concise and structured."
                        aiRouterManager.analyzeVisionBase64(prompt, pageB64, "image/jpeg")
                            .getOrElse { "Uploaded PDF '$fileName' registered (Vision AI offline: ${it.message})." }
                    } else {
                        "Uploaded PDF '$fileName' registered in dossier."
                    }
                    "PDF_DOC" to extracted.take(1800)
                }
                else -> {
                    _lastStatus.value = "Extracting text facts from $fileName..."
                    val rawText = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.use { stream ->
                            val buf = ByteArray(64 * 1024)
                            val read = stream.read(buf)
                            if (read > 0) String(buf, 0, read, Charsets.UTF_8) else ""
                        }.orEmpty()
                    }
                    val cleaned = cleanImportedText(rawText, fileName)
                    require(cleaned.isNotBlank()) { "Uploaded file '$fileName' did not contain readable text." }
                    "DOC_FILE" to cleaned.take(2000)
                }
            }

            val tile = OwnerIdentityTile(
                id = "tile_${System.currentTimeMillis()}",
                title = title,
                category = category,
                summary = extractedSummary,
                sourceLabel = fileName,
                createdAtMs = System.currentTimeMillis()
            )
            saveNewOrUpdatedTile(tile)
            memoryManager.upsertOwnerDossierSection(title, category, extractedSummary)
            memoryManager.logActivity("OwnerIdentity", "ImportFile", "Imported $category tile '$title' from $fileName")
            val msg = "Learned & stored '$title' into ClawOS Virtual Memory."
            _lastStatus.value = msg
            msg
        } catch (e: Exception) {
            _lastStatus.value = "File import failed: ${e.message}"
            throw e
        } finally {
            _isBusy.value = false
        }
    }

    /**
     * Scans device context on demand (apps, device hardware, contacts names if granted, recent Downloads/Documents)
     * and saves a permanent memory snapshot into OWNER_DOSSIER.md so ClawOS always remembers who the owner is.
     */
    suspend fun scanDeviceIntoMemory(): Result<String> = runCatching {
        _isBusy.value = true
        _lastStatus.value = "Scanning phone context into Virtual Memory..."
        try {
            val scanReport = withContext(Dispatchers.IO) {
                val actionEngine = DeviceActionEngine(context)
                val apps = actionEngine.getInstalledLaunchableApps(forceRefresh = true)

                val creativeApps = apps.filter {
                    val l = it.label.lowercase()
                    l.contains("capcut") || l.contains("tiktok") || l.contains("autocad") ||
                        l.contains("canva") || l.contains("lightroom") || l.contains("snapseed") ||
                        l.contains("photoshop") || l.contains("kine")
                }.map { it.label }

                val commsApps = apps.filter {
                    val l = it.label.lowercase()
                    l.contains("whatsapp") || l.contains("imo") || l.contains("telegram") ||
                        l.contains("messenger") || l.contains("facebook") || l.contains("instagram") ||
                        l.contains("gmail") || l.contains("discord")
                }.map { it.label }

                val financeApps = apps.filter {
                    val l = it.label.lowercase()
                    l.contains("bkash") || l.contains("nagad") || l.contains("rocket") ||
                        l.contains("upay") || l.contains("bank")
                }.map { it.label }

                // Contacts summary (if permission granted)
                val contactsGranted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.READ_CONTACTS
                ) == PackageManager.PERMISSION_GRANTED
                val contactSummary = if (contactsGranted) {
                    val names = collectKeyContactNames(limit = 22)
                    if (names.isEmpty()) "0 readable contacts"
                    else "${names.size}+ key contacts: ${names.joinToString(", ")}"
                } else {
                    "Contacts permission not granted yet"
                }

                // Recent folders / files summary
                val hasAllFiles = Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()
                val recentFiles = collectRecentFileNames(hasAllFiles = hasAllFiles, limit = 20)

                buildString {
                    appendLine("- Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})")
                    appendLine("- Total Installed Apps: ${apps.size}")
                    if (creativeApps.isNotEmpty()) appendLine("- Creator & Work Tools: ${creativeApps.joinToString(", ")}")
                    if (commsApps.isNotEmpty()) appendLine("- Social & Comms Apps: ${commsApps.joinToString(", ")}")
                    if (financeApps.isNotEmpty()) appendLine("- Finance Apps: ${financeApps.joinToString(", ")}")
                    appendLine("- Contacts Circle: $contactSummary")
                    if (recentFiles.isNotEmpty()) {
                        appendLine("- Recent Device Files: ${recentFiles.joinToString(", ")}")
                    } else if (!hasAllFiles) {
                        appendLine("- Folder Scan Note: Grant 'All Files Access' in Health tab for full Downloads/Documents scan.")
                    }
                }.trim()
            }

            val tile = OwnerIdentityTile(
                id = "tile_phone_scan",
                title = "Phone Context Scan",
                category = "PHONE_SCAN",
                summary = scanReport,
                sourceLabel = "On-Device Scan",
                createdAtMs = System.currentTimeMillis()
            )
            saveNewOrUpdatedTile(tile)
            memoryManager.upsertOwnerDossierSection("Phone Context Scan", "PHONE_SCAN", scanReport)
            memoryManager.logActivity("OwnerIdentity", "PhoneScan", "Scanned phone apps/contacts/files into Virtual Memory")
            val msg = "ফোন স্ক্যান সম্পন্ন! আপনার ডিভাইস, অ্যাপস, কন্টাক্ট ও ফাইল তথ্য ভার্চুয়াল মেমোরিতে সেভ হয়েছে।"
            _lastStatus.value = msg
            msg
        } finally {
            _isBusy.value = false
        }
    }

    private fun collectKeyContactNames(limit: Int): List<String> {
        val names = LinkedHashSet<String>()
        runCatching {
            val uri = ContactsContract.Contacts.CONTENT_URI
            val proj = arrayOf(ContactsContract.Contacts.DISPLAY_NAME, ContactsContract.Contacts.STARRED)
            context.contentResolver.query(
                uri,
                proj,
                null,
                null,
                "${ContactsContract.Contacts.STARRED} DESC, ${ContactsContract.Contacts.TIMES_CONTACTED} DESC"
            )?.use { c ->
                val nameIdx = c.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME)
                while (c.moveToNext() && names.size < limit) {
                    val n = c.getString(nameIdx)?.trim().orEmpty()
                    if (n.isNotBlank()) names.add(n)
                }
            }
        }
        return names.toList()
    }

    private fun collectRecentFileNames(hasAllFiles: Boolean, limit: Int): List<String> {
        val found = LinkedHashSet<String>()
        if (hasAllFiles) {
            val dirs = listOf(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            )
            dirs.forEach { dir ->
                runCatching {
                    dir?.listFiles()
                        ?.filter { it.isFile && !it.name.startsWith(".") }
                        ?.sortedByDescending { it.lastModified() }
                        ?.take(10)
                        ?.forEach { f ->
                            if (found.size < limit) found.add("${dir.name}/${f.name}")
                        }
                }
            }
        }
        if (found.size < limit && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val proj = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
                context.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    proj,
                    null,
                    null,
                    "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
                )?.use { c ->
                    val idx = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    while (c.moveToNext() && found.size < limit) {
                        val name = c.getString(idx)?.trim().orEmpty()
                        if (name.isNotBlank()) found.add(name)
                    }
                }
            }
        }
        return found.toList()
    }

    private fun resolveDisplayNameAndMime(uri: Uri): Pair<String, String> {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "uploaded_file"
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val resolved = c.getString(idx)?.trim().orEmpty()
                        if (resolved.isNotBlank()) name = resolved
                    }
                }
            }
        }
        val mime = context.contentResolver.getType(uri).orEmpty()
        return name to mime
    }

    private fun encodeImageUriAsJpegBase64(uri: Uri): String? = runCatching {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            val bmp = BitmapFactory.decodeStream(stream) ?: return null
            val maxDim = 768f
            val scale = minOf(1f, maxDim / maxOf(bmp.width, bmp.height).coerceAtLeast(1))
            val scaled = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    bmp,
                    (bmp.width * scale).toInt().coerceAtLeast(1),
                    (bmp.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else bmp
            val baos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 78, baos)
            if (scaled != bmp) scaled.recycle()
            bmp.recycle()
            Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        }
    }.getOrNull()

    private fun renderPdfFirstPageAsJpegBase64(uri: Uri): String? = runCatching {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
        pfd.use { fd ->
            PdfRenderer(fd).use { renderer ->
                if (renderer.pageCount <= 0) return null
                renderer.openPage(0).use { page ->
                    val w = page.width.coerceIn(480, 1080)
                    val h = (page.height.toFloat() * w / page.width.coerceAtLeast(1)).toInt().coerceIn(480, 1520)
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bmp)
                    canvas.drawColor(Color.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    val baos = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, 78, baos)
                    bmp.recycle()
                    Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                }
            }
        }
    }.getOrNull()

    private fun cleanImportedText(raw: String, fileName: String): String {
        if (fileName.endsWith(".vcf", ignoreCase = true)) {
            val names = Regex("""FN:(.*)""").findAll(raw).map { it.groupValues[1].trim() }.filter { it.isNotBlank() }.take(30).toList()
            if (names.isNotEmpty()) {
                return "Imported Contacts (.vcf): ${names.joinToString(", ")}"
            }
        }
        return raw.replace(Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]"), " ")
            .replace(Regex("\\s{3,}"), "\n\n")
            .trim()
    }

    private fun saveNewOrUpdatedTile(tile: OwnerIdentityTile) {
        val list = _tiles.value.toMutableList()
        val idx = list.indexOfFirst { it.id == tile.id || (it.title == tile.title && it.category == tile.category) }
        if (idx >= 0) {
            list[idx] = tile
        } else {
            list.add(0, tile)
        }
        persistTiles(list.take(30))
    }

    private fun persistTiles(list: List<OwnerIdentityTile>) {
        val arr = JSONArray()
        list.forEach { t ->
            arr.put(JSONObject().apply {
                put("id", t.id)
                put("title", t.title)
                put("category", t.category)
                put("summary", t.summary)
                put("sourceLabel", t.sourceLabel)
                put("createdAtMs", t.createdAtMs)
            })
        }
        vaultManager.savePersonalTilesJson(arr.toString())
        _tiles.value = list
    }

    private fun loadTiles(): List<OwnerIdentityTile> {
        return runCatching {
            val arr = JSONArray(vaultManager.getPersonalTilesJson())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                OwnerIdentityTile(
                    id = o.optString("id"),
                    title = o.optString("title"),
                    category = o.optString("category", "BIO"),
                    summary = o.optString("summary"),
                    sourceLabel = o.optString("sourceLabel", "Vault"),
                    createdAtMs = o.optLong("createdAtMs", 0L)
                )
            }
        }.getOrElse { emptyList() }
    }
}
