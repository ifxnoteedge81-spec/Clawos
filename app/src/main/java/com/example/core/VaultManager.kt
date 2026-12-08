package com.example.core

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

enum class ProviderTier { FREE, PAID }

enum class ProviderProtocol {
    FIREBASE_AI,
    GEMINI,
    OPENAI_COMPAT,
    ANTHROPIC,
    HUGGINGFACE,
    LOCAL_LITERT
}

data class AIProviderConfig(
    val id: String,
    val name: String,
    val baseUrl: String,
    val modelName: String,
    val tier: ProviderTier,
    val protocol: ProviderProtocol,
    val enabled: Boolean = true,
    val priority: Int = 10,
    val supportsVision: Boolean = false,
    val supportsSearchGrounding: Boolean = false,
    val isCustom: Boolean = false
)

data class OwnerVaultProfile(
    val ownerName: String = "Boss",
    val preferredLanguage: String = "Banglish + English",
    val emergencyPin: String = "2580",
    val shippingAddress: String = "",
    val phoneNumber: String = "",
    val fiverrBio: String = "",
    val githubRepo: String = "ifxnoteedge81-spec/Clawos",
    val dailyTokenBudget: Int = 150_000,
    val mobileDataGuardEnabled: Boolean = true,
    val offlineModeForced: Boolean = false,
    val secondaryDeviceId: String = ""
)

class VaultManager(private val context: Context) {

    companion object {
        private const val PREF_FILE = "clawos_secure_vault"
        private const val KEY_PROVIDERS_JSON = "providers_json"
        private const val KEY_API_PREFIX = "api_key_"
        private const val KEY_PROFILE_JSON = "owner_profile_json"
        private const val KEY_GITHUB_TOKEN = "github_private_token"
        private const val KEY_HF_TOKEN = "huggingface_read_token"
        private const val KEY_AUTO_CHECK_OTA = "auto_check_ota_on_launch"
        private const val KEY_TOKENS_USED_TODAY = "tokens_used_today"
        private const val KEY_TOKENS_DATE = "tokens_usage_date"
        private const val KEY_RESTRICTED_GUIDE_ACK = "restricted_settings_ack"
        private const val KEY_XOS_GUIDE_ACK = "xos_power_marathon_ack"
        private const val BACKUP_MAGIC = "CLAWOS_ENC_V1"
    }

    var isHardwareKeystoreBacked: Boolean = true
        private set

    private val prefs: SharedPreferences by lazy {
        runCatching {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                PREF_FILE,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }.getOrElse {
            isHardwareKeystoreBacked = false
            context.getSharedPreferences("${PREF_FILE}_fallback", Context.MODE_PRIVATE)
        }
    }

    private val _providers = MutableStateFlow<List<AIProviderConfig>>(emptyList())
    val providers: StateFlow<List<AIProviderConfig>> = _providers.asStateFlow()

    private val _profile = MutableStateFlow(OwnerVaultProfile())
    val profile: StateFlow<OwnerVaultProfile> = _profile.asStateFlow()

    private val _dailyTokensUsed = MutableStateFlow(0)
    val dailyTokensUsed: StateFlow<Int> = _dailyTokensUsed.asStateFlow()

    init {
        loadProviders()
        loadProfile()
        refreshDailyTokenCounter()
    }

    private fun defaultProviders(): List<AIProviderConfig> = listOf(
        AIProviderConfig(
            id = "local_litert_2b",
            name = "On-Device 2B-3B AI (LiteRT-LM)",
            baseUrl = "on-device://litert-lm",
            modelName = "gemma-4-E2B-it.litertlm",
            tier = ProviderTier.FREE,
            protocol = ProviderProtocol.LOCAL_LITERT,
            enabled = true,
            priority = 0,
            supportsVision = false,
            supportsSearchGrounding = false
        ),
        AIProviderConfig(
            id = "firebase_gemini_auto",
            name = "Gemini Auto (Built-in Free)",
            baseUrl = "firebase-ai-logic",
            modelName = "gemini-4-hydrogen",
            tier = ProviderTier.FREE,
            protocol = ProviderProtocol.FIREBASE_AI,
            enabled = true,
            priority = 1,
            supportsVision = true,
            supportsSearchGrounding = true
        ),
        AIProviderConfig(
            id = "gemini_free",
            name = "Google Gemini (Custom Key)",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            modelName = "gemini-2.5-flash",
            tier = ProviderTier.FREE,
            protocol = ProviderProtocol.GEMINI,
            enabled = true,
            priority = 1,
            supportsVision = true,
            supportsSearchGrounding = true
        ),
        AIProviderConfig(
            id = "groq_free",
            name = "Groq Llama 3.3",
            baseUrl = "https://api.groq.com/openai/v1",
            modelName = "llama-3.3-70b-versatile",
            tier = ProviderTier.FREE,
            protocol = ProviderProtocol.OPENAI_COMPAT,
            enabled = true,
            priority = 2,
            supportsVision = false,
            supportsSearchGrounding = false
        ),
        AIProviderConfig(
            id = "openrouter_free",
            name = "OpenRouter Free Pool",
            baseUrl = "https://openrouter.ai/api/v1",
            modelName = "meta-llama/llama-3.3-70b-instruct:free",
            tier = ProviderTier.FREE,
            protocol = ProviderProtocol.OPENAI_COMPAT,
            enabled = true,
            priority = 3,
            supportsVision = false,
            supportsSearchGrounding = false
        ),
        AIProviderConfig(
            id = "huggingface_free",
            name = "Hugging Face Inference",
            baseUrl = "https://router.huggingface.co/v1",
            modelName = "Qwen/Qwen2.5-72B-Instruct",
            tier = ProviderTier.FREE,
            protocol = ProviderProtocol.HUGGINGFACE,
            enabled = true,
            priority = 4,
            supportsVision = false,
            supportsSearchGrounding = false
        ),
        AIProviderConfig(
            id = "mistral_free",
            name = "Mistral Small",
            baseUrl = "https://api.mistral.ai/v1",
            modelName = "mistral-small-latest",
            tier = ProviderTier.FREE,
            protocol = ProviderProtocol.OPENAI_COMPAT,
            enabled = true,
            priority = 5,
            supportsVision = false,
            supportsSearchGrounding = false
        ),
        AIProviderConfig(
            id = "deepseek_paid",
            name = "DeepSeek Chat",
            baseUrl = "https://api.deepseek.com/v1",
            modelName = "deepseek-chat",
            tier = ProviderTier.PAID,
            protocol = ProviderProtocol.OPENAI_COMPAT,
            enabled = true,
            priority = 20,
            supportsVision = false,
            supportsSearchGrounding = false
        ),
        AIProviderConfig(
            id = "openai_paid",
            name = "OpenAI GPT-4o Mini",
            baseUrl = "https://api.openai.com/v1",
            modelName = "gpt-4o-mini",
            tier = ProviderTier.PAID,
            protocol = ProviderProtocol.OPENAI_COMPAT,
            enabled = true,
            priority = 21,
            supportsVision = true,
            supportsSearchGrounding = false
        ),
        AIProviderConfig(
            id = "anthropic_paid",
            name = "Anthropic Claude Sonnet",
            baseUrl = "https://api.anthropic.com/v1",
            modelName = "claude-sonnet-4-20250514",
            tier = ProviderTier.PAID,
            protocol = ProviderProtocol.ANTHROPIC,
            enabled = true,
            priority = 22,
            supportsVision = true,
            supportsSearchGrounding = false
        )
    )

    private fun loadProviders() {
        val raw = prefs.getString(KEY_PROVIDERS_JSON, null)
        if (raw.isNullOrBlank()) {
            val defaults = defaultProviders()
            saveProvidersList(defaults)
            _providers.value = defaults
            return
        }
        val parsed = runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { idx ->
                val obj = arr.getJSONObject(idx)
                AIProviderConfig(
                    id = obj.getString("id"),
                    name = obj.getString("name"),
                    baseUrl = obj.getString("baseUrl"),
                    modelName = obj.getString("modelName"),
                    tier = ProviderTier.valueOf(obj.optString("tier", ProviderTier.FREE.name)),
                    protocol = ProviderProtocol.valueOf(
                        obj.optString("protocol", ProviderProtocol.OPENAI_COMPAT.name)
                    ),
                    enabled = obj.optBoolean("enabled", true),
                    priority = obj.optInt("priority", 10),
                    supportsVision = obj.optBoolean("supportsVision", false),
                    supportsSearchGrounding = obj.optBoolean("supportsSearchGrounding", false),
                    isCustom = obj.optBoolean("isCustom", false)
                )
            }
        }.getOrElse { defaultProviders() }.toMutableList()
        var migrated = false
        if (parsed.none { it.protocol == ProviderProtocol.LOCAL_LITERT }) {
            val localDefault = defaultProviders().first { it.protocol == ProviderProtocol.LOCAL_LITERT }
            parsed.add(0, localDefault)
            migrated = true
        }
        if (parsed.none { it.protocol == ProviderProtocol.FIREBASE_AI }) {
            val builtIn = defaultProviders().first { it.protocol == ProviderProtocol.FIREBASE_AI }
            parsed.add(0, builtIn)
            migrated = true
        }
        for (i in parsed.indices) {
            val item = parsed[i]
            if (item.id == "gemini_free" && item.modelName == "gemini-3.5-flash-lite") {
                parsed[i] = item.copy(modelName = "gemini-2.5-flash")
                migrated = true
            }
        }
        if (migrated) {
            saveProvidersList(parsed)
        }
        _providers.value = parsed.sortedWith(compareBy<AIProviderConfig> { it.tier.ordinal }.thenBy { it.priority })
    }

    private fun saveProvidersList(list: List<AIProviderConfig>) {
        val arr = JSONArray()
        list.forEach { p ->
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("baseUrl", p.baseUrl)
                put("modelName", p.modelName)
                put("tier", p.tier.name)
                put("protocol", p.protocol.name)
                put("enabled", p.enabled)
                put("priority", p.priority)
                put("supportsVision", p.supportsVision)
                put("supportsSearchGrounding", p.supportsSearchGrounding)
                put("isCustom", p.isCustom)
            })
        }
        prefs.edit().putString(KEY_PROVIDERS_JSON, arr.toString()).apply()
    }

    fun upsertProvider(config: AIProviderConfig, apiKey: String? = null) {
        val current = _providers.value.toMutableList()
        val idx = current.indexOfFirst { it.id == config.id }
        if (idx >= 0) {
            current[idx] = config
        } else {
            current.add(config)
        }
        val sorted = current.sortedWith(compareBy<AIProviderConfig> { it.tier.ordinal }.thenBy { it.priority })
        saveProvidersList(sorted)
        if (apiKey != null) {
            setApiKey(config.id, apiKey)
        }
        _providers.value = sorted
    }

    fun deleteCustomProvider(providerId: String) {
        val filtered = _providers.value.filterNot { it.id == providerId && it.isCustom }
        saveProvidersList(filtered)
        prefs.edit().remove(KEY_API_PREFIX + providerId).apply()
        _providers.value = filtered
    }

    fun getApiKey(providerId: String): String {
        return prefs.getString(KEY_API_PREFIX + providerId, "").orEmpty().trim()
    }

    fun setApiKey(providerId: String, apiKey: String) {
        prefs.edit().putString(KEY_API_PREFIX + providerId, apiKey.trim()).apply()
    }

    fun hasAnyConfiguredApiKey(): Boolean {
        val hasLocalModel = getLocalModelPath().let { it.isNotBlank() && File(it).exists() }
        return hasLocalModel || _providers.value.any {
            it.enabled && (it.protocol == ProviderProtocol.FIREBASE_AI || getApiKey(it.id).isNotBlank())
        }
    }

    fun getLocalModelPath(): String = prefs.getString("local_litert_model_path", "").orEmpty().trim()
    fun saveLocalModelPath(path: String) {
        prefs.edit().putString("local_litert_model_path", path.trim()).apply()
    }

    fun getLocalModelId(): String = prefs.getString("local_litert_model_id", "gemma-4-e2b").orEmpty().ifBlank { "gemma-4-e2b" }
    fun saveLocalModelId(id: String) {
        prefs.edit().putString("local_litert_model_id", id.trim()).apply()
    }

    private fun loadProfile() {
        val raw = prefs.getString(KEY_PROFILE_JSON, null)
        if (raw.isNullOrBlank()) {
            _profile.value = OwnerVaultProfile()
            return
        }
        _profile.value = runCatching {
            val obj = JSONObject(raw)
            OwnerVaultProfile(
                ownerName = obj.optString("ownerName", "Boss"),
                preferredLanguage = obj.optString("preferredLanguage", "Banglish + English"),
                emergencyPin = obj.optString("emergencyPin", "2580"),
                shippingAddress = obj.optString("shippingAddress", ""),
                phoneNumber = obj.optString("phoneNumber", ""),
                fiverrBio = obj.optString("fiverrBio", ""),
                githubRepo = obj.optString("githubRepo", "ifxnoteedge81-spec/Clawos")
                    .takeIf { it.isNotBlank() && it != "OWNER/REPO" }
                    ?: "ifxnoteedge81-spec/Clawos",
                dailyTokenBudget = obj.optInt("dailyTokenBudget", 150_000),
                mobileDataGuardEnabled = obj.optBoolean("mobileDataGuardEnabled", true),
                offlineModeForced = obj.optBoolean("offlineModeForced", false),
                secondaryDeviceId = obj.optString("secondaryDeviceId", "")
            )
        }.getOrElse { OwnerVaultProfile() }
    }

    fun updateProfile(profile: OwnerVaultProfile) {
        val obj = JSONObject().apply {
            put("ownerName", profile.ownerName)
            put("preferredLanguage", profile.preferredLanguage)
            put("emergencyPin", profile.emergencyPin)
            put("shippingAddress", profile.shippingAddress)
            put("phoneNumber", profile.phoneNumber)
            put("fiverrBio", profile.fiverrBio)
            put("githubRepo", profile.githubRepo)
            put("dailyTokenBudget", profile.dailyTokenBudget)
            put("mobileDataGuardEnabled", profile.mobileDataGuardEnabled)
            put("offlineModeForced", profile.offlineModeForced)
            put("secondaryDeviceId", profile.secondaryDeviceId)
        }
        prefs.edit().putString(KEY_PROFILE_JSON, obj.toString()).apply()
        _profile.value = profile
    }

    fun getGithubToken(): String = prefs.getString(KEY_GITHUB_TOKEN, "").orEmpty().trim()

    fun setGithubToken(token: String) {
        prefs.edit().putString(KEY_GITHUB_TOKEN, token.trim()).apply()
    }

    fun getHuggingFaceToken(): String = prefs.getString(KEY_HF_TOKEN, "").orEmpty().trim()

    fun setHuggingFaceToken(token: String) {
        prefs.edit().putString(KEY_HF_TOKEN, token.trim()).apply()
    }

    fun isAutoCheckOtaEnabled(): Boolean = prefs.getBoolean(KEY_AUTO_CHECK_OTA, true)

    fun setAutoCheckOtaEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_CHECK_OTA, enabled).apply()
    }

    fun isRestrictedSettingsAcknowledged(): Boolean =
        prefs.getBoolean(KEY_RESTRICTED_GUIDE_ACK, false)

    fun setRestrictedSettingsAcknowledged(ack: Boolean) {
        prefs.edit().putBoolean(KEY_RESTRICTED_GUIDE_ACK, ack).apply()
    }

    fun isXosGuideAcknowledged(): Boolean =
        prefs.getBoolean(KEY_XOS_GUIDE_ACK, false)

    fun setXosGuideAcknowledged(ack: Boolean) {
        prefs.edit().putBoolean(KEY_XOS_GUIDE_ACK, ack).apply()
    }

    fun getVoiceprintsJson(): String =
        prefs.getString("owner_voiceprints_json", "[]").orEmpty().ifBlank { "[]" }

    fun saveVoiceprintsJson(json: String) {
        prefs.edit().putString("owner_voiceprints_json", json).apply()
    }

    fun getVoiceprintPartsJson(): String =
        prefs.getString("owner_voiceprint_parts_json", "[]").orEmpty().ifBlank { "[]" }

    fun saveVoiceprintPartsJson(json: String) {
        prefs.edit().putString("owner_voiceprint_parts_json", json).apply()
    }

    fun getFaceEmbeddingJson(): String =
        prefs.getString("owner_face_embedding_json", "").orEmpty()

    fun saveFaceEmbeddingJson(json: String) {
        prefs.edit().putString("owner_face_embedding_json", json).apply()
    }

    fun getFaceEmbeddingsJson(): String {
        val multi = prefs.getString("owner_face_embeddings_json", "").orEmpty()
        if (multi.isNotBlank()) return multi
        val single = getFaceEmbeddingJson()
        return if (single.isNotBlank()) "[$single]" else "[]"
    }

    fun saveFaceEmbeddingsJson(json: String) {
        prefs.edit().putString("owner_face_embeddings_json", json).apply()
    }

    fun getOwnerAvatarPath(): String =
        prefs.getString("owner_avatar_path", "").orEmpty()

    fun saveOwnerAvatarPath(path: String) {
        prefs.edit().putString("owner_avatar_path", path).apply()
    }

    fun getPersonalTilesJson(): String =
        prefs.getString("owner_personal_tiles_json", "[]").orEmpty().ifBlank { "[]" }

    fun savePersonalTilesJson(json: String) {
        prefs.edit().putString("owner_personal_tiles_json", json).apply()
    }

    fun getOrCreateHmacSecret(): String {
        val existing = prefs.getString("antitheft_hmac_secret", "").orEmpty()
        if (existing.isNotBlank()) return existing
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val hex = bytes.joinToString("") { "%02x".format(it) }
        prefs.edit().putString("antitheft_hmac_secret", hex).apply()
        return hex
    }

    fun setHmacSecret(secret: String) {
        prefs.edit().putString("antitheft_hmac_secret", secret.trim()).apply()
    }

    fun isAntiTheftArmed(): Boolean = prefs.getBoolean("antitheft_armed", false)
    fun setAntiTheftArmed(armed: Boolean) {
        prefs.edit().putBoolean("antitheft_armed", armed).apply()
    }

    fun isQuickSettingsGuardEnabled(): Boolean = prefs.getBoolean("qs_guard_enabled", false)
    fun setQuickSettingsGuardEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("qs_guard_enabled", enabled).apply()
    }

    fun getBaselineSimSnapshot(): String = prefs.getString("baseline_sim_snapshot", "").orEmpty()
    fun saveBaselineSimSnapshot(snapshot: String) {
        prefs.edit().putString("baseline_sim_snapshot", snapshot).apply()
    }

    fun getRemoteRelayUrl(): String = prefs.getString("remote_relay_url", "").orEmpty()
    fun setRemoteRelayUrl(url: String) {
        prefs.edit().putString("remote_relay_url", url.trim()).apply()
    }

    fun getLastOwnerCheckInMillis(): Long =
        prefs.getLong("deadman_last_checkin", System.currentTimeMillis())

    fun recordOwnerCheckIn() {
        prefs.edit().putLong("deadman_last_checkin", System.currentTimeMillis()).apply()
    }

    fun getDeadManHours(): Int = prefs.getInt("deadman_hours", 72)
    fun setDeadManHours(hours: Int) {
        prefs.edit().putInt("deadman_hours", hours.coerceIn(1, 720)).apply()
    }

    fun getVoipConfigJson(): String = prefs.getString("voip_sip_twilio_json", "{}").orEmpty()
    fun saveVoipConfigJson(json: String) {
        prefs.edit().putString("voip_sip_twilio_json", json).apply()
    }

    fun isClirPrivatePrefixEnabled(): Boolean = prefs.getBoolean("clir_prefix_31", false)
    fun setClirPrivatePrefixEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("clir_prefix_31", enabled).apply()
    }

    fun isHandsFreeWakeEnabled(): Boolean = prefs.getBoolean("hands_free_wake_enabled", true)
    fun setHandsFreeWakeEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("hands_free_wake_enabled", enabled).apply()
    }

    fun isVoiceLockEnabled(): Boolean = prefs.getBoolean("owner_voice_lock_enabled", true)
    fun setVoiceLockEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("owner_voice_lock_enabled", enabled).apply()
    }

    fun isContinuousVoiceChatEnabled(): Boolean = prefs.getBoolean("continuous_voice_chat_enabled", true)
    fun setContinuousVoiceChatEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("continuous_voice_chat_enabled", enabled).apply()
    }

    fun isSilentWakeEnabled(): Boolean = prefs.getBoolean("silent_always_on_wake", true)
    fun setSilentWakeEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("silent_always_on_wake", enabled).apply()
    }

    fun getVoiceprintSchemaVersion(): Int = prefs.getInt("voiceprint_schema_version", 1)
    fun setVoiceprintSchemaVersion(version: Int) {
        prefs.edit().putInt("voiceprint_schema_version", version).apply()
    }

    fun getWakeWordsCsv(): String = prefs.getString(
        "hands_free_wake_words",
        "claw,clawos,hey claw,hello claw,jarvis,boss,ক্ল,হ্যালো,শুনছো,শোনো,এই যে,বস"
    ).orEmpty().ifBlank { "claw,clawos,hey claw,hello claw,jarvis,boss,ক্ল,হ্যালো,শুনছো,শোনো,এই যে,বস" }

    fun setWakeWordsCsv(csv: String) {
        prefs.edit().putString("hands_free_wake_words", csv.trim()).apply()
    }

    private fun todayKey(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    fun refreshDailyTokenCounter(): Int {
        val savedDate = prefs.getString(KEY_TOKENS_DATE, "")
        val today = todayKey()
        if (savedDate != today) {
            prefs.edit()
                .putString(KEY_TOKENS_DATE, today)
                .putInt(KEY_TOKENS_USED_TODAY, 0)
                .apply()
            _dailyTokensUsed.value = 0
            return 0
        }
        val used = prefs.getInt(KEY_TOKENS_USED_TODAY, 0)
        _dailyTokensUsed.value = used
        return used
    }

    fun recordTokensUsed(tokens: Int) {
        if (tokens <= 0) return
        val current = refreshDailyTokenCounter()
        val updated = current + tokens
        prefs.edit()
            .putString(KEY_TOKENS_DATE, todayKey())
            .putInt(KEY_TOKENS_USED_TODAY, updated)
            .apply()
        _dailyTokensUsed.value = updated
    }

    fun isWithinDailyTokenBudget(): Boolean {
        val used = refreshDailyTokenCounter()
        return used < _profile.value.dailyTokenBudget
    }

    suspend fun exportEncryptedBackup(destinationUri: Uri, passphrase: String): Result<Int> =
        withContext(Dispatchers.IO) {
            runCatching {
                require(passphrase.length >= 4) { "Passphrase or PIN must be at least 4 characters." }
                val zipBytes = buildBackupZipBytes()
                val encrypted = encryptAesGcm(zipBytes, passphrase)
                context.contentResolver.openOutputStream(destinationUri)?.use { out ->
                    out.write(encrypted)
                    out.flush()
                } ?: error("Could not open destination URI for writing.")
                encrypted.size
            }
        }

    suspend fun importEncryptedBackup(sourceUri: Uri, passphrase: String): Result<Int> =
        withContext(Dispatchers.IO) {
            runCatching {
                require(passphrase.length >= 4) { "Passphrase or PIN must be at least 4 characters." }
                val encryptedBytes = context.contentResolver.openInputStream(sourceUri)?.use {
                    it.readBytes()
                } ?: error("Could not open backup URI for reading.")
                val zipBytes = decryptAesGcm(encryptedBytes, passphrase)
                var restoredCount = 0
                ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            val cleanName = entry.name.replace("..", "")
                            when {
                                cleanName == "vault_profile.json" -> {
                                    val json = zis.readBytes().toString(Charsets.UTF_8)
                                    prefs.edit().putString(KEY_PROFILE_JSON, json).apply()
                                    loadProfile()
                                    restoredCount++
                                }
                                cleanName.startsWith("openclaw_memory/") ||
                                    cleanName.startsWith("openclaw_skills/") -> {
                                    val target = File(context.filesDir, cleanName)
                                    target.parentFile?.mkdirs()
                                    target.writeBytes(zis.readBytes())
                                    restoredCount++
                                }
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
                restoredCount
            }
        }

    private fun buildBackupZipBytes(): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            val memDir = File(context.filesDir, "openclaw_memory")
            if (memDir.exists()) {
                memDir.walkTopDown().filter { it.isFile }.forEach { file ->
                    val rel = "openclaw_memory/" + file.relativeTo(memDir).path
                    zos.putNextEntry(ZipEntry(rel))
                    zos.write(file.readBytes())
                    zos.closeEntry()
                }
            }
            val skillDir = File(context.filesDir, "openclaw_skills")
            if (skillDir.exists()) {
                skillDir.walkTopDown().filter { it.isFile }.forEach { file ->
                    val rel = "openclaw_skills/" + file.relativeTo(skillDir).path
                    zos.putNextEntry(ZipEntry(rel))
                    zos.write(file.readBytes())
                    zos.closeEntry()
                }
            }
            val profileRaw = prefs.getString(KEY_PROFILE_JSON, "{}") ?: "{}"
            zos.putNextEntry(ZipEntry("vault_profile.json"))
            zos.write(profileRaw.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    private fun encryptAesGcm(plain: ByteArray, passphrase: String): ByteArray {
        val rng = SecureRandom()
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val key = deriveAesKey(passphrase, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val cipherText = cipher.doFinal(plain)
        return ByteArrayOutputStream().apply {
            write(BACKUP_MAGIC.toByteArray(Charsets.US_ASCII))
            write(salt)
            write(iv)
            write(cipherText)
        }.toByteArray()
    }

    private fun decryptAesGcm(payload: ByteArray, passphrase: String): ByteArray {
        val magicBytes = BACKUP_MAGIC.toByteArray(Charsets.US_ASCII)
        require(payload.size > magicBytes.size + 28) { "Invalid backup file size." }
        val header = payload.copyOfRange(0, magicBytes.size)
        require(header.contentEquals(magicBytes)) { "Unrecognized backup format." }
        val saltStart = magicBytes.size
        val ivStart = saltStart + 16
        val dataStart = ivStart + 12
        val salt = payload.copyOfRange(saltStart, ivStart)
        val iv = payload.copyOfRange(ivStart, dataStart)
        val cipherText = payload.copyOfRange(dataStart, payload.size)
        val key = deriveAesKey(passphrase, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        return cipher.doFinal(cipherText)
    }

    private fun deriveAesKey(passphrase: String, salt: ByteArray): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, 65_536, 256)
        val secret = factory.generateSecret(spec).encoded
        return SecretKeySpec(secret, "AES")
    }
}
