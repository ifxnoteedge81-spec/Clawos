package com.example.ai

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.Settings
import com.example.accessibility.AgentAccessibilityService
import com.example.accessibility.UiActionStep
import org.json.JSONArray
import org.json.JSONObject

data class InstalledAppEntry(
    val label: String,
    val packageName: String
)

data class PendingActionPlan(
    val summary: String,
    val rawActionJson: String,
    val steps: List<UiActionStep>
)

data class ParsedAiOutcome(
    val cleanReplyText: String,
    val actionExecutionNote: String? = null,
    val pendingConfirmationPlan: PendingActionPlan? = null,
    val navigateToTab: String? = null,
    val callTarget: String? = null,
    val triggerDeviceScan: Boolean = false
)

class DeviceActionEngine(private val context: Context) {

    companion object {
        private val ACTION_TAG_REGEX = Regex("""<claw_action>\s*(\{[\s\S]*?\})\s*</claw_action>""")

        private val APP_ALIASES: Map<String, List<String>> = mapOf(
            "youtube" to listOf("youtube", "ইউটিউব"),
            "whatsapp" to listOf("whatsapp", "হোয়াটসঅ্যাপ", "ওয়াটসঅ্যাপ", "হোয়াটসঅ্যাপ"),
            "facebook" to listOf("facebook", "ফেসবুক"),
            "instagram" to listOf("instagram", "ইনস্টাগ্রাম"),
            "tiktok" to listOf("tiktok", "টিকটক", "টিক টক"),
            "capcut" to listOf("capcut", "ক্যাপকাট", "ক্যাপ কাট"),
            "chrome" to listOf("chrome", "ক্রোম", "browser", "ব্রাউজার"),
            "camera" to listOf("camera", "ক্যামেরা"),
            "gallery" to listOf("gallery", "photos", "গ্যালারি", "ফটো"),
            "play store" to listOf("play store", "playstore", "প্লে স্টোর"),
            "gmail" to listOf("gmail", "জিমেইল", "ইমেইল"),
            "maps" to listOf("maps", "google maps", "ম্যাপ", "ম্যাপস"),
            "messages" to listOf("messages", "sms", "মেসেজ"),
            "phone" to listOf("phone", "dialer", "ফোন", "ডায়ালার"),
            "imo" to listOf("imo", "ইমো"),
            "telegram" to listOf("telegram", "টেলিগ্রাম"),
            "bkash" to listOf("bkash", "বিকাশ"),
            "nagad" to listOf("nagad", "নগদ"),
            "autocad" to listOf("autocad", "অটোক্যাড"),
            "files" to listOf("files", "file manager", "ফাইল", "মাই ফাইলস"),
            "clock" to listOf("clock", "alarm", "ঘড়ি", "অ্যালার্ম"),
            "calculator" to listOf("calculator", "ক্যালকুলেটর")
        )
    }

    @Volatile
    private var cachedApps: List<InstalledAppEntry> = emptyList()
    @Volatile
    private var lastCacheAtMs: Long = 0L

    fun getInstalledLaunchableApps(forceRefresh: Boolean = false): List<InstalledAppEntry> {
        val now = System.currentTimeMillis()
        if (!forceRefresh && cachedApps.isNotEmpty() && (now - lastCacheAtMs) < 60_000L) {
            return cachedApps
        }
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(mainIntent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(mainIntent, 0)
        }
        val list = resolved.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            if (pkg == context.packageName) return@mapNotNull null
            val label = info.loadLabel(pm)?.toString()?.trim().orEmpty().ifBlank { pkg }
            InstalledAppEntry(label = label, packageName = pkg)
        }.distinctBy { it.packageName }.sortedBy { it.label.lowercase() }

        cachedApps = list
        lastCacheAtMs = now
        return list
    }

    fun buildContextSummaryForPrompt(userQuery: String = ""): String {
        val allApps = getInstalledLaunchableApps()
        val qLower = userQuery.lowercase()
        val prioritized = allApps.filter { app ->
            qLower.contains(app.label.lowercase()) ||
                APP_ALIASES.any { (canon, forms) ->
                    app.label.lowercase().contains(canon) && forms.any { qLower.contains(it) || userQuery.contains(it) }
                }
        }
        val apps = (prioritized + allApps).distinctBy { it.packageName }.take(15)
        val acc = AgentAccessibilityService.status.value
        val screenTree = if (acc.isServiceConnected && !acc.privacyBlinded) {
            AgentAccessibilityService.instance?.inspectCurrentUiTreeSummary()?.take(450).orEmpty()
        } else ""

        return buildString {
            appendLine("## Device Control")
            appendLine("Accessibility: ${if (acc.isServiceConnected) "ON(pkg=${acc.activePackage})" else "OFF"}")
            if (apps.isNotEmpty()) {
                appendLine("Apps: " + apps.joinToString(", ") { "${it.label}(${it.packageName})" })
            }
            if (screenTree.isNotBlank()) {
                appendLine("ActiveUI:")
                appendLine(screenTree)
            }
        }
    }

    /**
     * Sub-10ms deterministic intent matcher for natural Bengali / Banglish / English
     * device commands without paying a multi-second cloud LLM round-trip.
     */
    fun tryExecuteFastNaturalAction(normalizedInput: String): Pair<String, String>? {
        val trimmed = normalizedInput.trim()
        val lower = trimmed.lowercase()

        // Never hijack genuine analytical questions or creative writing requests
        val isAnalyticalOrChat = trimmed.contains("?") || listOf(
            "কীভাবে", "কিভাবে", "কেন", "কীভাবে", "লিখে দাও", "গল্প", "বুঝিয়ে", "ব্যাখ্যা",
            "পরামর্শ", "ভাবো", "বলো তো", "how to", "why ", "what is", "explain", "write a", "tell me about"
        ).any { lower.contains(it) || trimmed.contains(it) }
        if (isAnalyticalOrChat) return null

        val acc = AgentAccessibilityService.instance

        // 1. Facebook Post / Status shortcut
        if ((lower.contains("facebook") || trimmed.contains("ফেসবুক")) &&
            (lower.contains("post") || trimmed.contains("পোস্ট") || trimmed.contains("স্ট্যাটাস") ||
                lower.contains("write") || trimmed.contains("লেখা"))
        ) {
            val currentPkg = AgentAccessibilityService.status.value.activePackage
            if (acc != null && currentPkg.contains("facebook", ignoreCase = true)) {
                acc.clickElementWithSelfHealing("What's on your mind")
                return "ফেসবুকের পোস্ট লেখার অপশন ওপেন করছি, বস!" to "Virtual Hands: Tap Facebook post composer"
            }
            val (ok, note) = openApp("facebook")
            if (ok) {
                if (acc != null) {
                    acc.clickElementWithSelfHealing("What's on your mind")
                }
                return "ফেসবুক ওপেন করে পোস্ট লেখার অপশন চালু করছি, বস!" to "$note + Composer trigger"
            }
        }

        // 2. YouTube quick search
        if ((lower.contains("youtube") || trimmed.contains("ইউটিউব")) &&
            (lower.contains("search") || lower.contains("play") || trimmed.contains("খোঁজো") ||
                trimmed.contains("সার্চ") || trimmed.contains("চালাও"))
        ) {
            val cleanQuery = trimmed
                .replace(Regex("(?i)(on youtube|youtube|ইউটিউবে|ইউটিউব|search for|search|play|খোঁজো|সার্চ করো|সার্চ|চালাও|দাও|করে)"), " ")
                .trim()
            if (cleanQuery.isNotBlank()) {
                val ytIntent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(cleanQuery)}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val ok = runCatching { context.startActivity(ytIntent) }.isSuccess
                if (ok) return "ইউটিউবে '$cleanQuery' সার্চ করছি, বস!" to "YouTube search: $cleanQuery"
            }
        }

        // 3. Direct Navigation / Scroll / Popup dismissal anywhere in short imperative
        when {
            lower == "back" || lower.contains("go back") || trimmed.contains("ব্যাক করো") ||
                trimmed == "ব্যাক" || trimmed.contains("পিছনে যাও") -> {
                val ok = acc?.performNavigationAction("back") ?: false
                return (if (ok) "ব্যাক করা হয়েছে, বস।" else "ব্যাক করতে Accessibility চালু করুন।") to "Global Back"
            }
            lower == "home" || lower.contains("go home") || lower.contains("home screen") ||
                trimmed.contains("হোম স্ক্রিন") || trimmed.contains("হোমে যাও") -> {
                val ok = acc?.performNavigationAction("home") ?: false
                return (if (ok) "হোম স্ক্রিনে যাওয়া হয়েছে।" else "হোম নেভিগেশনের জন্য Accessibility চালু করুন।") to "Global Home"
            }
            lower.contains("recents") || trimmed.contains("রিসেন্ট অ্যাপ") -> {
                val ok = acc?.performNavigationAction("recents") ?: false
                return (if (ok) "রিসেন্ট অ্যাপস খোলা হয়েছে।" else "Accessibility চালু করুন।") to "Global Recents"
            }
            lower.contains("scroll down") || trimmed.contains("নিচে স্ক্রল") || trimmed.contains("নিচে নামো") -> {
                val ok = acc?.performScroll("down") ?: false
                return (if (ok) "নিচে স্ক্রল করেছি।" else "স্ক্রল করতে Accessibility চালু করুন।") to "Scroll down"
            }
            lower.contains("scroll up") || trimmed.contains("উপরে স্ক্রল") || trimmed.contains("উপরে উঠো") -> {
                val ok = acc?.performScroll("up") ?: false
                return (if (ok) "উপরে স্ক্রল করেছি।" else "স্ক্রল করতে Accessibility চালু করুন।") to "Scroll up"
            }
            lower.contains("dismiss popup") || lower.contains("close popup") ||
                trimmed.contains("পপআপ বন্ধ") || trimmed.contains("অ্যাড কাটো") -> {
                val count = acc?.dismissPopupsHumanLike() ?: 0
                return "স্ক্রিনের ${count}টি পপআপ সরানো হয়েছে।" to "Dismissed $count popups"
            }
            lower.contains("open notification") || lower.contains("show notification") ||
                trimmed.contains("নোটিফিকেশন দেখাও") || trimmed.contains("নোটিফিকেশন নামাও") -> {
                val ok = acc?.performNavigationAction("notifications") ?: false
                return (if (ok) "নোটিফিকেশন প্যানেল নামানো হয়েছে।" else "Accessibility চালু করুন।") to "Notifications shade"
            }
            lower.contains("quick settings") || trimmed.contains("কুইক সেটিংস") -> {
                val ok = acc?.performNavigationAction("quick_settings") ?: false
                return (if (ok) "কুইক সেটিংস খোলা হয়েছে।" else "Accessibility চালু করুন।") to "Quick settings"
            }
            lower == "lock screen" || lower == "lock phone" || trimmed.contains("স্ক্রিন লক করো") || trimmed.contains("ফোন লক করো") -> {
                val ok = acc?.performNavigationAction("lock_screen") ?: false
                return (if (ok) "ফোনের স্ক্রিন লক করা হয়েছে।" else "স্ক্রিন লক করতে Accessibility চালু করুন।") to "Lock screen"
            }
        }

        // 3b. Instant Hardware Volume Controls
        val audioMgr = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (audioMgr != null) {
            when {
                lower.contains("volume up") || lower.contains("increase volume") ||
                    trimmed.contains("ভলিউম বাড়াও") || trimmed.contains("ভলিউম বাড়ান") ||
                    trimmed.contains("সাউন্ড বাড়াও") || trimmed.contains("আওয়াজ বাড়াও") -> {
                    audioMgr.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                    return "মিডিয়া ভলিউম বাড়ানো হয়েছে, বস।" to "Volume Up"
                }
                lower.contains("volume down") || lower.contains("decrease volume") ||
                    trimmed.contains("ভলিউম কমাও") || trimmed.contains("ভলিউম কমান") ||
                    trimmed.contains("সাউন্ড কমাও") || trimmed.contains("আওয়াজ কমাও") -> {
                    audioMgr.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                    return "মিডিয়া ভলিউম কমানো হয়েছে, বস।" to "Volume Down"
                }
                lower == "mute" || lower.contains("mute volume") || lower.contains("mute media") ||
                    trimmed.contains("সাউন্ড মিউট") || trimmed.contains("ভলিউম মিউট") -> {
                    audioMgr.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                    return "মিডিয়া সাউন্ড মিউট করা হয়েছে।" to "Volume Mute"
                }
                lower == "unmute" || lower.contains("unmute volume") ||
                    trimmed.contains("আনমিউট করো") || trimmed.contains("সাউন্ড চালু করো") -> {
                    audioMgr.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
                    return "সাউন্ড আনমিউট করা হয়েছে।" to "Volume Unmute"
                }
            }
        }

        // 3c. Quick Timer (e.g. "set timer 5 minutes" / "5 মিনিটের টাইমার")
        val timerMatch = Regex("""(?:set timer(?: for)?|timer)\s*(\d{1,3})\s*(sec|second|seconds|min|minute|minutes|m|s)?""", RegexOption.IGNORE_CASE).find(trimmed)
            ?: Regex("""(\d{1,3})\s*(?:মিনিট|মিনিটের|সেকেন্ড|সেকেন্ডের)\s*টাইমার""").find(trimmed)
        if (timerMatch != null) {
            val amount = timerMatch.groupValues[1].toIntOrNull()?.coerceIn(1, 3600) ?: 60
            val unit = timerMatch.groupValues.getOrNull(2).orEmpty().lowercase()
            val isSeconds = unit.startsWith("s") || trimmed.contains("সেকেন্ড")
            val seconds = if (isSeconds) amount else amount * 60
            val timerIntent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { context.startActivity(timerIntent) }.isSuccess) {
                return "${if (isSeconds) "$amount সেকেন্ডের" else "$amount মিনিটের"} টাইমার সেট করা হয়েছে!" to "Timer ${seconds}s"
            }
        }

        // 3d. Direct Google / Web Search
        if (lower.startsWith("google ") || lower.startsWith("search google for ") ||
            trimmed.startsWith("গুগলে খোঁজো ") || trimmed.startsWith("গুগল করো ")
        ) {
            val q = trimmed
                .removePrefix("google ").removePrefix("Google ")
                .removePrefix("search google for ").removePrefix("Search google for ")
                .removePrefix("গুগলে খোঁজো ").removePrefix("গুগল করো ")
                .trim()
            if (q.isNotBlank()) {
                val searchIntent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://www.google.com/search?q=${Uri.encode(q)}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (runCatching { context.startActivity(searchIntent) }.isSuccess) {
                    return "গুগলে '$q' সার্চ করছি, বস!" to "Google search: $q"
                }
            }
        }

        // 4. Settings sub-section launch (even in multi-word natural Bengali/Banglish sentences)
        val hasActionVerb = listOf(
            "open", "launch", "start", "show", "go to", "turn on", "enable", "check",
            "খোলো", "খুলে দাও", "খুলো", "ওপেন", "চালু", "যাও", "দেখাও", "অন করো"
        ).any { lower.contains(it) || trimmed.contains(it) }

        if (hasActionVerb && (lower.contains("setting") || trimmed.contains("সেটিংস") ||
                lower.contains("wifi") || trimmed.contains("ওয়াইফাই") || trimmed.contains("ওয়াইফাই") ||
                lower.contains("bluetooth") || trimmed.contains("ব্লুটুথ") ||
                lower.contains("accessibility") || trimmed.contains("অ্যাক্সেসিবিলিটি"))
        ) {
            val (ok, note) = openSystemSettings(trimmed)
            if (ok) return "$note — ওপেন করেছি, বস।" to note
        }

        // 5. Fast App Launcher (matches aliases or any installed app + launch verb, e.g. "ফেসবুকটা একটু ওপেন করে দাও")
        if (hasActionVerb || trimmed.split(Regex("\\s+")).size <= 3) {
            val matchedAlias = APP_ALIASES.entries.firstOrNull { (canonical, forms) ->
                lower.contains(canonical) || forms.any { lower.contains(it) || trimmed.contains(it) }
            }
            if (matchedAlias != null) {
                val (ok, note) = openApp(matchedAlias.key)
                if (ok) return "${matchedAlias.key.replaceFirstChar { it.uppercase() }} ওপেন করেছি, বস!" to note
            }
            if (hasActionVerb) {
                val candidateApp = getInstalledLaunchableApps().firstOrNull { app ->
                    app.label.length >= 3 && lower.contains(app.label.lowercase())
                }
                if (candidateApp != null) {
                    val (ok, note) = openApp(candidateApp.label, candidateApp.packageName)
                    if (ok) return "${candidateApp.label} ওপেন করেছি, বস!" to note
                }
            }
        }

        return null
    }

    fun findBestMatchingApp(query: String): InstalledAppEntry? {
        val q = query.trim().lowercase()
        if (q.isBlank()) return null
        val apps = getInstalledLaunchableApps()

        // 1. Exact package match
        apps.firstOrNull { it.packageName.equals(q, ignoreCase = true) }?.let { return it }

        // 2. Canonical alias mapping (Bengali/Banglish/English -> canonical)
        val expandedTerms = mutableListOf(q)
        APP_ALIASES.forEach { (canonical, forms) ->
            if (forms.any { q.contains(it, ignoreCase = true) }) {
                expandedTerms.add(canonical)
            }
        }

        for (term in expandedTerms) {
            apps.firstOrNull { it.label.equals(term, ignoreCase = true) }?.let { return it }
        }
        for (term in expandedTerms) {
            apps.firstOrNull { it.label.lowercase().contains(term) }?.let { return it }
        }
        for (term in expandedTerms) {
            apps.firstOrNull { it.packageName.lowercase().contains(term.replace(" ", "")) }?.let { return it }
        }
        return null
    }

    fun openApp(target: String, explicitPackage: String? = null): Pair<Boolean, String> {
        val pm = context.packageManager
        val directPkg = explicitPackage?.takeIf { it.isNotBlank() }
        val match = if (directPkg != null) {
            InstalledAppEntry(target.ifBlank { directPkg }, directPkg)
        } else {
            findBestMatchingApp(target)
        }

        if (match == null) {
            return false to "Could not find installed app matching '$target'."
        }

        val launchIntent = pm.getLaunchIntentForPackage(match.packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return false to "${match.label} (${match.packageName}) cannot be launched directly."

        return runCatching {
            context.startActivity(launchIntent)
            true to "Opened ${match.label}"
        }.getOrElse {
            false to "Failed to launch ${match.label}: ${it.localizedMessage}"
        }
    }

    fun openSystemSettings(section: String): Pair<Boolean, String> {
        val key = section.trim().lowercase()
        val action = when {
            key.contains("wifi") || key.contains("wi-fi") || key.contains("ওয়াইফাই") -> Settings.ACTION_WIFI_SETTINGS
            key.contains("bluetooth") || key.contains("ব্লুটুথ") -> Settings.ACTION_BLUETOOTH_SETTINGS
            key.contains("display") || key.contains("brightness") || key.contains("ডিসপ্লে") -> Settings.ACTION_DISPLAY_SETTINGS
            key.contains("sound") || key.contains("volume") || key.contains("সাউন্ড") -> Settings.ACTION_SOUND_SETTINGS
            key.contains("battery") || key.contains("ব্যাটারি") -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            key.contains("access") || key.contains("অ্যাক্সেসিবিলিটি") -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            key.contains("app") || key.contains("অ্যাপ") -> Settings.ACTION_APPLICATION_SETTINGS
            key.contains("location") || key.contains("gps") || key.contains("লোকেশন") -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            key.contains("security") || key.contains("lock") || key.contains("সিকিউরিটি") -> Settings.ACTION_SECURITY_SETTINGS
            key.contains("storage") || key.contains("স্টোরেজ") -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
            key.contains("notif") || key.contains("নোটিফিকেশন") -> Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS
            key.contains("data") || key.contains("network") || key.contains("নেটওয়ার্ক") -> Settings.ACTION_WIRELESS_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val launched = runCatching { context.startActivity(intent) }.isSuccess
        if (!launched) {
            val fallback = Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val fallbackOk = runCatching { context.startActivity(fallback) }.isSuccess
            return fallbackOk to if (fallbackOk) "Opened Android Settings" else "Unable to open Settings."
        }
        return true to "Opened Android Settings (${section.ifBlank { "Main" }})"
    }

    fun parseAndHandleAiReply(
        rawReply: String,
        onToggleTorch: (Boolean) -> Boolean
    ): ParsedAiOutcome {
        val match = ACTION_TAG_REGEX.find(rawReply)
            ?: return ParsedAiOutcome(cleanReplyText = rawReply.trim())

        val cleanText = rawReply.replace(match.value, "").trim()
        val jsonStr = match.groupValues[1]
        val obj = runCatching { JSONObject(jsonStr) }.getOrNull()
            ?: return ParsedAiOutcome(cleanReplyText = cleanText.ifBlank { rawReply.trim() })

        val action = obj.optString("action").lowercase().trim()
        val target = obj.optString("target").trim()
        val pkg = obj.optString("package").trim()
        val textArg = obj.optString("text").trim()
        val direction = obj.optString("direction").trim()
        val confirmNeeded = obj.optBoolean("confirm_needed", false)
        val planSummary = obj.optString("plan_summary").trim()
            .ifBlank { obj.optString("plan").trim() }
            .ifBlank { "Execute $action ${target.ifBlank { textArg }}".trim() }

        if (confirmNeeded || action == "multi_step") {
            val steps = parseSteps(obj, action, target, pkg, textArg, direction)
            if (confirmNeeded && steps.isNotEmpty()) {
                return ParsedAiOutcome(
                    cleanReplyText = cleanText.ifBlank { planSummary },
                    pendingConfirmationPlan = PendingActionPlan(
                        summary = planSummary,
                        rawActionJson = jsonStr,
                        steps = steps
                    )
                )
            }
        }

        val acc = AgentAccessibilityService.instance
        return when (action) {
            "open_app" -> {
                val (ok, note) = openApp(target, pkg.ifBlank { null })
                ParsedAiOutcome(cleanReplyText = cleanText.ifBlank { note }, actionExecutionNote = note.takeIf { ok || cleanText.isNotBlank() } ?: note)
            }
            "open_settings" -> {
                val (ok, note) = openSystemSettings(target)
                ParsedAiOutcome(cleanReplyText = cleanText.ifBlank { note }, actionExecutionNote = note.takeIf { ok || cleanText.isNotBlank() } ?: note)
            }
            "tap_ui" -> {
                if (acc == null) {
                    ParsedAiOutcome(
                        cleanReplyText = cleanText,
                        actionExecutionNote = "Enable Accessibility Service in Organs/Health tab so Virtual Hands can tap '$target'."
                    )
                } else {
                    acc.clickElementWithSelfHealing(target)
                    ParsedAiOutcome(cleanReplyText = cleanText, actionExecutionNote = "Virtual Hands tapping '$target'")
                }
            }
            "type_ui" -> {
                if (acc == null) {
                    ParsedAiOutcome(
                        cleanReplyText = cleanText,
                        actionExecutionNote = "Enable Accessibility Service to type text automatically."
                    )
                } else {
                    val submit = obj.optBoolean("submit", false)
                    val ok = acc.typeTextOnActiveScreen(textArg, target.ifBlank { null }, submit)
                    ParsedAiOutcome(
                        cleanReplyText = cleanText,
                        actionExecutionNote = if (ok) "Typed '$textArg'" else "No active editable text box found on screen."
                    )
                }
            }
            "scroll" -> {
                if (acc == null) {
                    ParsedAiOutcome(
                        cleanReplyText = cleanText,
                        actionExecutionNote = "Enable Accessibility Service to scroll hands-free."
                    )
                } else {
                    val dir = direction.ifBlank { target }.ifBlank { "down" }
                    val ok = acc.performScroll(dir)
                    ParsedAiOutcome(cleanReplyText = cleanText, actionExecutionNote = if (ok) "Scrolled $dir" else "Scroll skipped")
                }
            }
            "global_nav" -> {
                if (acc == null) {
                    ParsedAiOutcome(
                        cleanReplyText = cleanText,
                        actionExecutionNote = "Enable Accessibility Service for Back/Home/Recents navigation."
                    )
                } else {
                    val ok = acc.performNavigationAction(target)
                    ParsedAiOutcome(cleanReplyText = cleanText, actionExecutionNote = if (ok) "Navigated $target" else "Navigation action failed")
                }
            }
            "dismiss_popups" -> {
                val count = acc?.dismissPopupsHumanLike() ?: 0
                ParsedAiOutcome(cleanReplyText = cleanText, actionExecutionNote = "Dismissed $count popup(s)")
            }
            "torch" -> {
                val en = obj.optBoolean("enabled", !target.equals("off", ignoreCase = true))
                val ok = onToggleTorch(en)
                ParsedAiOutcome(
                    cleanReplyText = cleanText,
                    actionExecutionNote = if (ok) "Flashlight ${if (en) "ON" else "OFF"}" else "Flashlight unavailable"
                )
            }
            "navigate_tab" -> {
                ParsedAiOutcome(
                    cleanReplyText = cleanText,
                    navigateToTab = target.uppercase(),
                    actionExecutionNote = "Switching ClawOS tab -> ${target.uppercase()}"
                )
            }
            "call_contact" -> {
                ParsedAiOutcome(
                    cleanReplyText = cleanText,
                    callTarget = target
                )
            }
            "scan_device" -> {
                ParsedAiOutcome(
                    cleanReplyText = cleanText,
                    triggerDeviceScan = true,
                    actionExecutionNote = "Scanning phone context into Virtual Memory"
                )
            }
            "open_url" -> {
                val url = target.ifBlank { textArg }
                if (url.startsWith("http")) {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    val ok = runCatching { context.startActivity(intent) }.isSuccess
                    ParsedAiOutcome(cleanReplyText = cleanText, actionExecutionNote = if (ok) "Opened $url" else "Could not open URL")
                } else {
                    ParsedAiOutcome(cleanReplyText = cleanText)
                }
            }
            "multi_step" -> {
                val steps = parseSteps(obj, action, target, pkg, textArg, direction)
                if (steps.isEmpty()) {
                    ParsedAiOutcome(cleanReplyText = cleanText)
                } else {
                    ParsedAiOutcome(
                        cleanReplyText = cleanText.ifBlank { planSummary },
                        pendingConfirmationPlan = PendingActionPlan(
                            summary = planSummary,
                            rawActionJson = jsonStr,
                            steps = steps
                        )
                    )
                }
            }
            else -> ParsedAiOutcome(cleanReplyText = cleanText)
        }
    }

    private fun parseSteps(
        obj: JSONObject,
        action: String,
        target: String,
        pkg: String,
        textArg: String,
        direction: String
    ): List<UiActionStep> {
        val arr: JSONArray? = obj.optJSONArray("steps")
        if (arr != null && arr.length() > 0) {
            return (0 until arr.length()).mapNotNull { i ->
                val s = arr.optJSONObject(i) ?: return@mapNotNull null
                UiActionStep(
                    action = s.optString("action").lowercase().trim(),
                    target = s.optString("target").trim(),
                    packageName = s.optString("package").trim(),
                    text = s.optString("text").trim(),
                    direction = s.optString("direction").trim(),
                    submit = s.optBoolean("submit", false)
                )
            }
        }
        return listOf(
            UiActionStep(
                action = action,
                target = target,
                packageName = pkg,
                text = textArg,
                direction = direction,
                submit = obj.optBoolean("submit", false)
            )
        )
    }

    suspend fun executeActionPlan(
        plan: PendingActionPlan,
        onToggleTorch: (Boolean) -> Boolean
    ): String {
        val acc = AgentAccessibilityService.instance
        val logs = mutableListOf<String>()
        for (step in plan.steps) {
            when (step.action) {
                "open_app" -> {
                    val (_, note) = openApp(step.target, step.packageName.ifBlank { null })
                    logs.add(note)
                    kotlinx.coroutines.delay(450L)
                }
                "open_settings" -> {
                    val (_, note) = openSystemSettings(step.target)
                    logs.add(note)
                    kotlinx.coroutines.delay(300L)
                }
                "tap_ui" -> {
                    if (acc == null) {
                        logs.add("Accessibility inactive (skipped tap '${step.target}')")
                    } else {
                        acc.clickElementWithSelfHealing(step.target)
                        logs.add("Tap '${step.target}'")
                        kotlinx.coroutines.delay(220L)
                    }
                }
                "type_ui" -> {
                    if (acc == null) {
                        logs.add("Accessibility inactive (skipped typing)")
                    } else {
                        val ok = acc.typeTextOnActiveScreen(step.text, step.target.ifBlank { null }, step.submit)
                        logs.add(if (ok) "Typed '${step.text}'" else "Type failed")
                        kotlinx.coroutines.delay(150L)
                    }
                }
                "scroll" -> {
                    acc?.performScroll(step.direction.ifBlank { step.target }.ifBlank { "down" })
                    logs.add("Scroll ${step.direction.ifBlank { "down" }}")
                    kotlinx.coroutines.delay(180L)
                }
                "global_nav" -> {
                    acc?.performNavigationAction(step.target)
                    logs.add("Nav ${step.target}")
                    kotlinx.coroutines.delay(180L)
                }
                "torch" -> {
                    val on = !step.target.equals("off", ignoreCase = true)
                    onToggleTorch(on)
                    logs.add("Torch ${if (on) "ON" else "OFF"}")
                }
                "wait" -> {
                    kotlinx.coroutines.delay(400L)
                }
            }
        }
        return if (logs.isEmpty()) "Executed plan." else logs.joinToString(" → ")
    }
}
