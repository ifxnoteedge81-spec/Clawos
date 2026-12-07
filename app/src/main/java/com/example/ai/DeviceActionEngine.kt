package com.example.ai

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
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

    fun buildContextSummaryForPrompt(): String {
        val apps = getInstalledLaunchableApps().take(45)
        val acc = AgentAccessibilityService.status.value
        val screenTree = if (acc.isServiceConnected && !acc.privacyBlinded) {
            AgentAccessibilityService.instance?.inspectCurrentUiTreeSummary()?.take(900).orEmpty()
        } else ""

        return buildString {
            appendLine("## Device Control & Virtual Hands Context")
            appendLine("Accessibility Virtual Hands: ${if (acc.isServiceConnected) "CONNECTED (activePkg=${acc.activePackage})" else "NOT ENABLED"}")
            appendLine("ClawOS Tabs: COMMAND, ORGANS, BROWSER, GUARD, HEALTH, MEMORY, SETTINGS")
            if (apps.isNotEmpty()) {
                appendLine("Installed Apps (sample): " + apps.joinToString(", ") { "${it.label}(${it.packageName})" })
            }
            if (screenTree.isNotBlank()) {
                appendLine("Current Active Screen UI Tree:")
                appendLine(screenTree)
            }
        }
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
                    kotlinx.coroutines.delay(1300L)
                }
                "open_settings" -> {
                    val (_, note) = openSystemSettings(step.target)
                    logs.add(note)
                    kotlinx.coroutines.delay(900L)
                }
                "tap_ui" -> {
                    if (acc == null) {
                        logs.add("Accessibility inactive (skipped tap '${step.target}')")
                    } else {
                        acc.clickElementWithSelfHealing(step.target)
                        logs.add("Tap '${step.target}'")
                        kotlinx.coroutines.delay(900L)
                    }
                }
                "type_ui" -> {
                    if (acc == null) {
                        logs.add("Accessibility inactive (skipped typing)")
                    } else {
                        val ok = acc.typeTextOnActiveScreen(step.text, step.target.ifBlank { null }, step.submit)
                        logs.add(if (ok) "Typed '${step.text}'" else "Type failed")
                        kotlinx.coroutines.delay(700L)
                    }
                }
                "scroll" -> {
                    acc?.performScroll(step.direction.ifBlank { step.target }.ifBlank { "down" })
                    logs.add("Scroll ${step.direction.ifBlank { "down" }}")
                    kotlinx.coroutines.delay(650L)
                }
                "global_nav" -> {
                    acc?.performNavigationAction(step.target)
                    logs.add("Nav ${step.target}")
                    kotlinx.coroutines.delay(650L)
                }
                "torch" -> {
                    val on = !step.target.equals("off", ignoreCase = true)
                    onToggleTorch(on)
                    logs.add("Torch ${if (on) "ON" else "OFF"}")
                }
                "wait" -> {
                    kotlinx.coroutines.delay(1200L)
                }
            }
        }
        return if (logs.isEmpty()) "Executed plan." else logs.joinToString(" → ")
    }
}
