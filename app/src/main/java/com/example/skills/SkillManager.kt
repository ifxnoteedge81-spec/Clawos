package com.example.skills

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File

data class SkillPlaybook(
    val id: String,
    val title: String,
    val triggers: List<String>,
    val markdownContent: String
)

class SkillManager(private val context: Context) {

    private val skillsDir = File(context.filesDir, "openclaw_skills").apply { mkdirs() }

    private val _skills = MutableStateFlow<List<SkillPlaybook>>(emptyList())
    val skills: StateFlow<List<SkillPlaybook>> = _skills.asStateFlow()

    init {
        seedDefaultSkillsIfMissing()
        reloadSkills()
    }

    private fun seedDefaultSkillsIfMissing() {
        val defaults = listOf(
            "capcut_social_publish" to """
                ---
                id: capcut_social_publish
                title: CapCut & Social Publishing Workflow
                triggers: capcut, tiktok, facebook, instagram, reels, video, edit, hashtag
                ---
                # CapCut -> Social Publishing Playbook
                1. Prefer cached UI routines in `ROUTINES.json` before invoking AI Vision.
                2. Offer proactive creative enhancements (hook timing, 9:16 framing, trending Bengali/English captions).
                3. When exporting `.mp4`, analyze key frames via `MediaMetadataRetriever` for title, description, and hashtags.
                4. Always confirm account/page selection if multiple pages exist before publishing.
            """.trimIndent(),
            "smart_call_triage" to """
                ---
                id: smart_call_triage
                title: Smart Call Announcer & Disambiguation
                triggers: call, phone, ring, whatsapp, imo, messenger, abbu, ammu, busy
                ---
                # Smart Call & Contact Playbook
                1. Always check `MEMORY.md` Learned Contact Relations before querying Contacts.
                2. If multiple contacts match (e.g., Abbu, Father Office, Dad), NEVER guess: ask the owner and offer to save the permanent relation.
                3. On incoming call decline ("No / ব্যস্ত আছি"), send polite assistant reply offering to relay urgent matters.
            """.trimIndent(),
            "ecommerce_checkout_guard" to """
                ---
                id: ecommerce_checkout_guard
                title: E-Commerce, Ticketing & Payment Handover
                triggers: daraz, chaldal, amazon, shohoz, railway, ticket, buy, order, bkash, nagad, otp, fiverr
                ---
                # E-Commerce & Handover Playbook
                1. Compare prices, seat classes, or seller ratings before recommending checkout.
                2. Autofill shipping address from encrypted `VaultManager` when requested.
                3. STOP & HANDOVER immediately when CAPTCHA, KYC selfie, or bKash/Nagad/Card payment screen appears.
                4. Resume smoothly when owner says "Done / হয়েছে, বাকিটা করো".
            """.trimIndent(),
            "infinix_xos_survival" to """
                ---
                id: infinix_xos_survival
                title: Infinix XOS & Hardware Guard Playbook
                triggers: infinix, xos, battery, pocket, lock, sensor, overheat, thermal, restricted
                ---
                # Infinix XOS Reliability Playbook
                1. Enforce Battery <15% pause for heavy CameraX / Media3 jobs unless charging.
                2. Enforce Thermal >42C cooldown throttling.
                3. Guide owner through Android 13+ "Allow restricted settings" and XOS Power Marathon exemption if services are killed.
            """.trimIndent()
        )

        defaults.forEach { (id, md) ->
            val dir = File(skillsDir, id).apply { mkdirs() }
            val file = File(dir, "SKILL.md")
            if (!file.exists()) {
                file.writeText(md)
            }
        }
    }

    fun reloadSkills() {
        val loaded = skillsDir.listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull { dir ->
                val mdFile = File(dir, "SKILL.md")
                if (!mdFile.exists()) return@mapNotNull null
                parseSkillFile(dir.name, mdFile.readText())
            }
            ?.sortedBy { it.title }
            ?: emptyList()
        _skills.value = loaded
    }

    private fun parseSkillFile(id: String, raw: String): SkillPlaybook {
        val titleLine = raw.lines().firstOrNull { it.startsWith("title:") }
            ?.substringAfter("title:")?.trim() ?: id
        val triggersLine = raw.lines().firstOrNull { it.startsWith("triggers:") }
            ?.substringAfter("triggers:")?.trim().orEmpty()
        val triggers = triggersLine.split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        return SkillPlaybook(
            id = id,
            title = titleLine,
            triggers = triggers,
            markdownContent = raw
        )
    }

    /**
     * Lazy-loads ONLY the matching SKILL.md playbooks for the current query
     * so base system prompts remain compact and token-efficient.
     */
    fun resolveMatchingSkillsContext(prompt: String): String {
        val lower = prompt.lowercase()
        val matched = _skills.value.filter { skill ->
            skill.triggers.any { trigger -> lower.contains(trigger) }
        }
        if (matched.isEmpty()) return ""
        return buildString {
            appendLine("## Lazy-Loaded SKILL.md Instructions")
            matched.forEach { skill ->
                appendLine("### ${skill.title}")
                appendLine(skill.markdownContent.take(900))
                appendLine()
            }
        }
    }

    suspend fun saveSkill(id: String, markdown: String) = withContext(Dispatchers.IO) {
        val safeId = id.lowercase().replace(Regex("[^a-z0-9_]"), "_").ifBlank { "custom_skill" }
        val dir = File(skillsDir, safeId).apply { mkdirs() }
        File(dir, "SKILL.md").writeText(markdown)
        reloadSkills()
    }
}
