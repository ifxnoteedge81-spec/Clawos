package com.example.ai

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.example.core.AIProviderConfig
import com.example.core.LaneQueue
import com.example.core.ProviderProtocol
import com.example.core.ProviderTier
import com.example.core.VaultManager
import com.example.memory.ContactMatch
import com.example.memory.MemoryManager
import com.example.memory.PendingDisambiguation
import com.example.sensors.SensorHealthManager
import com.example.skills.SkillManager
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class NetworkStatus(
    val isOnline: Boolean = false,
    val isWifi: Boolean = false,
    val isCellular: Boolean = false
)

sealed class AgentExecutionResult {
    data class Success(
        val replyText: String,
        val providerLabel: String,
        val tierLabel: String,
        val tokensEstimated: Int,
        val usedOfflineEngine: Boolean = false,
        val executedIntentSummary: String? = null,
        val navigateToTab: String? = null
    ) : AgentExecutionResult()

    data class NeedsDisambiguation(
        val disambiguation: PendingDisambiguation,
        val promptMessage: String
    ) : AgentExecutionResult()

    data class NeedsActionConfirmation(
        val plan: PendingActionPlan,
        val promptMessage: String
    ) : AgentExecutionResult()

    data class BlockedByGuard(
        val reason: String,
        val canOverrideOnce: Boolean = false
    ) : AgentExecutionResult()
}

class AIRouterManager(
    private val context: Context,
    private val laneQueue: LaneQueue,
    private val vaultManager: VaultManager,
    private val memoryManager: MemoryManager,
    private val skillManager: SkillManager,
    private val sensorHealthManager: SensorHealthManager,
    private val localLlmEngine: LocalLlmEngine? = null
) {

    companion object {
        private const val TAG = "AIRouterManager"
        private const val PRIMARY_TIMEOUT_MS = 20_000L
        private const val FALLBACK_TIMEOUT_MS = 30_000L
        private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
        private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
        private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
            "unavailable",
            "overloaded",
            "high demand",
            "resource exhausted",
            "resource_exhausted",
            "quota",
            "rate limit",
            "too many requests",
            "deadline exceeded"
        )
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private var torchEnabled = false
    val actionEngine = DeviceActionEngine(context)
    var onScanDeviceIntoMemory: (suspend () -> String)? = null

    private val primaryFirebaseModel: GenerativeModel by lazy {
        createFirebaseModel(modelName = "gemini-4-hydrogen", level = ThinkingLevel.LOW)
    }

    private val fallbackFirebaseModel: GenerativeModel by lazy {
        createFirebaseModel(modelName = "gemini-3.5-flash-lite", level = ThinkingLevel.MINIMAL)
    }

    private val _lastActiveRoute = MutableStateFlow("Gemini Auto (Free Ready)")
    val lastActiveRoute: StateFlow<String> = _lastActiveRoute.asStateFlow()

    private fun thinkingLevelForModel(modelName: String): ThinkingLevel {
        return if (modelName.contains("flash-lite", ignoreCase = true)) {
            ThinkingLevel.MINIMAL
        } else {
            ThinkingLevel.LOW
        }
    }

    private fun createFirebaseModel(
        modelName: String,
        level: ThinkingLevel,
        systemInstructionText: String? = null
    ): GenerativeModel {
        return Firebase.ai.generativeModel(
            modelName = modelName,
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            },
            systemInstruction = systemInstructionText?.takeIf { it.isNotBlank() }?.let { sys ->
                content { text(sys) }
            }
        )
    }

    private fun isTransientAiFailure(e: Throwable): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun <T> runFirebaseWithFallback(
        primary: GenerativeModel = primaryFirebaseModel,
        fallback: GenerativeModel = fallbackFirebaseModel,
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary Firebase AI model timed out after ${PRIMARY_TIMEOUT_MS}ms; failing over", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary Firebase AI model hit transient error; failing over", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallback) }
    }

    fun getNetworkStatus(): NetworkStatus {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return NetworkStatus()
        val network = cm.activeNetwork ?: return NetworkStatus()
        val caps = cm.getNetworkCapabilities(network) ?: return NetworkStatus()
        val online = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        return NetworkStatus(isOnline = online, isWifi = wifi, isCellular = cellular)
    }

    suspend fun processOwnerCommand(
        rawInput: String,
        requireVision: Boolean = false,
        bypassMobileDataGuardOnce: Boolean = false
    ): AgentExecutionResult = laneQueue.enqueue(LaneQueue.LANE_GATEWAY) {
        val normalized = memoryManager.normalizeBanglish(rawInput)
        if (normalized.isBlank()) {
            return@enqueue AgentExecutionResult.Success(
                replyText = "Ready for your command.",
                providerLabel = "Local Gateway",
                tierLabel = "LOCAL",
                tokensEstimated = 0,
                usedOfflineEngine = true
            )
        }

        // Record the owner's prompt immediately so commands never vanish silently on guard/network failure.
        memoryManager.recordTurn("user", rawInput, "Owner", estimateTokens(rawInput))

        // 1. Deterministic Local / Hardware / Google Intent / Contact Disambiguation check
        val localOutcome = tryHandleDeterministicCommand(normalized)
        if (localOutcome != null) {
            when (localOutcome) {
                is AgentExecutionResult.Success -> {
                    memoryManager.recordTurn("assistant", localOutcome.replyText, localOutcome.providerLabel, 0)
                    memoryManager.logActivity("Gateway", "LocalCommand", localOutcome.replyText)
                }
                is AgentExecutionResult.NeedsDisambiguation -> {
                    memoryManager.recordTurn("assistant", localOutcome.promptMessage, "Contacts Resolver", 0)
                }
                is AgentExecutionResult.NeedsActionConfirmation -> {
                    memoryManager.recordTurn("assistant", localOutcome.promptMessage, "Virtual Hands", 0)
                }
                is AgentExecutionResult.BlockedByGuard -> {
                    memoryManager.recordTurn("assistant", localOutcome.reason, "System Guard", 0)
                }
            }
            return@enqueue localOutcome
        }

        val profile = vaultManager.profile.value
        val net = getNetworkStatus()
        val health = sensorHealthManager.health.value

        // 2. Offline Mode: Use Built-in On-Device 2B-3B AI if loaded, else static offline helper
        if (profile.offlineModeForced || !net.isOnline) {
            val localEngine = localLlmEngine
            if (localEngine != null && localEngine.state.value.modelReady && !requireVision) {
                val localProvider = vaultManager.providers.value.firstOrNull {
                    it.protocol == ProviderProtocol.LOCAL_LITERT && it.enabled
                }
                if (localProvider != null) {
                    val localPrompt = buildCompactSystemContext(normalized, health, forLocalEngine = true)
                    val localAttempt = localEngine.generateReply(localPrompt, normalized)
                    if (localAttempt.isSuccess) {
                        return@enqueue finalizeAiReply(
                            rawReply = localAttempt.getOrThrow(),
                            provider = localProvider,
                            systemContext = localPrompt,
                            normalized = normalized,
                            heavyNotice = ""
                        )
                    }
                }
            }
            val offlineReply = buildOfflineFallbackReply(normalized)
            memoryManager.recordTurn("assistant", offlineReply, "Offline Basic Mode", 0)
            _lastActiveRoute.value = "Offline Basic Mode"
            return@enqueue AgentExecutionResult.Success(
                replyText = offlineReply,
                providerLabel = "Offline Basic Mode",
                tierLabel = "OFFLINE",
                tokensEstimated = 0,
                usedOfflineEngine = true
            )
        }

        // 3. Daily Token Budget Guard
        if (!vaultManager.isWithinDailyTokenBudget()) {
            val reason = "Daily API token budget (${profile.dailyTokenBudget}) reached. Increase budget in Settings or switch to Offline Basic Mode."
            memoryManager.recordTurn("assistant", reason, "Budget Guard", 0)
            return@enqueue AgentExecutionResult.BlockedByGuard(
                reason = reason,
                canOverrideOnce = false
            )
        }

        // 4. Mobile Data Guard for heavy/vision calls
        if (profile.mobileDataGuardEnabled && net.isCellular && !net.isWifi && !bypassMobileDataGuardOnce) {
            if (requireVision || normalized.length > 500) {
                val reason = "Mobile Data Guard paused this heavy/Vision AI request because Wi-Fi is disconnected."
                memoryManager.recordTurn("assistant", reason, "Mobile Data Guard", 0)
                return@enqueue AgentExecutionResult.BlockedByGuard(
                    reason = reason,
                    canOverrideOnce = true
                )
            }
        }

        // 5. Battery Thermal & <15% Guard notice
        val heavyNotice = if (health.pauseHeavyMediaTasks && requireVision) {
            "Battery below 15% (not charging): heavy CameraX/Media3 tasks paused; executing text-only AI reasoning.\n\n"
        } else if (health.isThermalWarning) {
            "Thermal guard active (${health.batteryTempC}C): minimizing heavy background loads.\n\n"
        } else {
            ""
        }

        // 6. Auto On-Device-2B -> Free -> Paid Smart Routing
        val orderedProviders = buildOrderedCandidateList(requireVision = requireVision && !health.pauseHeavyMediaTasks)
        if (orderedProviders.isEmpty()) {
            val reason = "No AI provider active. Download a 2B-3B on-device model or add a Gemini/Groq/OpenRouter API key in Settings."
            memoryManager.recordTurn("assistant", reason, "AI Router", 0)
            return@enqueue AgentExecutionResult.BlockedByGuard(
                reason = reason,
                canOverrideOnce = false
            )
        }

        val systemContext = buildCompactSystemContext(normalized, health, forLocalEngine = false)

        val failureTrace = mutableListOf<String>()
        for (provider in orderedProviders) {
            if (provider.protocol == ProviderProtocol.LOCAL_LITERT) {
                val localEngine = localLlmEngine ?: continue
                if (!localEngine.state.value.modelReady) continue
                val localPrompt = buildCompactSystemContext(normalized, health, forLocalEngine = true)
                val attempt = localEngine.generateReply(localPrompt, normalized)
                if (attempt.isSuccess) {
                    return@enqueue finalizeAiReply(
                        rawReply = attempt.getOrThrow(),
                        provider = provider,
                        systemContext = localPrompt,
                        normalized = normalized,
                        heavyNotice = heavyNotice
                    )
                } else {
                    val errMsg = attempt.exceptionOrNull()?.message ?: "local inference failed"
                    failureTrace.add("${provider.name}: $errMsg")
                    memoryManager.logActivity("AIRouter", "Failover", "${provider.name} failed -> $errMsg")
                    continue
                }
            }

            if (provider.protocol == ProviderProtocol.FIREBASE_AI) {
                if (!ensureFirebaseInitialized(context)) {
                    Log.w(TAG, "Skipping Firebase AI: FirebaseApp not initialized in this build")
                    failureTrace.add("${provider.name}: Firebase not initialized in this build")
                    continue
                }
                try {
                    val replyText = invokeFirebaseAiText(provider, systemContext, normalized)
                    return@enqueue finalizeAiReply(
                        rawReply = replyText,
                        provider = provider,
                        systemContext = systemContext,
                        normalized = normalized,
                        heavyNotice = heavyNotice
                    )
                } catch (e: TimeoutCancellationException) {
                    val errMsg = "Firebase AI timed out: ${e.message ?: "deadline exceeded"}"
                    Log.e(TAG, errMsg, e)
                    failureTrace.add("${provider.name} (${provider.tier}): $errMsg")
                    memoryManager.logActivity("AIRouter", "Failover", "${provider.name} failed -> $errMsg")
                    continue
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val errMsg = e.localizedMessage ?: e.javaClass.simpleName
                    Log.e(TAG, "Firebase AI failed for ${provider.modelName}; continuing failover", e)
                    failureTrace.add("${provider.name} (${provider.tier}): $errMsg")
                    memoryManager.logActivity("AIRouter", "Failover", "${provider.name} failed -> $errMsg")
                    continue
                }
            }

            val apiKey = vaultManager.getApiKey(provider.id)
            if (apiKey.isBlank()) continue

            val attempt = withContext(Dispatchers.IO) {
                invokeProvider(
                    provider = provider,
                    apiKey = apiKey,
                    systemPrompt = systemContext,
                    userMessage = normalized,
                    useSearchGrounding = provider.supportsSearchGrounding && needsWebGrounding(normalized)
                )
            }

            if (attempt.isSuccess) {
                return@enqueue finalizeAiReply(
                    rawReply = attempt.getOrThrow(),
                    provider = provider,
                    systemContext = systemContext,
                    normalized = normalized,
                    heavyNotice = heavyNotice
                )
            } else {
                val errMsg = attempt.exceptionOrNull()?.message ?: "unknown error"
                failureTrace.add("${provider.name} (${provider.tier}): $errMsg")
                memoryManager.logActivity("AIRouter", "Failover", "${provider.name} failed -> $errMsg")
            }
        }

        val failReason = "All active AI providers failed:\n" + failureTrace.joinToString("\n")
        memoryManager.recordTurn("assistant", failReason, "AI Router Error", 0)
        return@enqueue AgentExecutionResult.BlockedByGuard(
            reason = failReason,
            canOverrideOnce = false
        )
    }

    suspend fun resolveDisambiguationSelection(
        pending: PendingDisambiguation,
        chosen: ContactMatch,
        saveRelationLabel: String?
    ): AgentExecutionResult = laneQueue.enqueue(LaneQueue.LANE_GATEWAY) {
        if (!saveRelationLabel.isNullOrBlank()) {
            memoryManager.saveLearnedContactRelation(
                alias = pending.queryTerm,
                contact = chosen,
                relationLabel = saveRelationLabel
            )
            memoryManager.logActivity(
                "Memory",
                "LearnedRelation",
                "${pending.queryTerm} -> ${chosen.displayName} (${chosen.phoneNumber}) as $saveRelationLabel"
            )
        }
        val launched = launchPhoneCallOrDialer(chosen.phoneNumber)
        val relationNote = if (!saveRelationLabel.isNullOrBlank()) {
            " Saved permanently to MEMORY.md as '$saveRelationLabel'."
        } else {
            ""
        }
        val reply = "${if (launched) "Calling" else "Prepared dialer for"} ${chosen.displayName} (${chosen.phoneNumber}).$relationNote"
        memoryManager.recordTurn("assistant", reply, "Contacts Resolver", 0)
        AgentExecutionResult.Success(
            replyText = reply,
            providerLabel = "Contacts Resolver",
            tierLabel = "LOCAL",
            tokensEstimated = 0,
            usedOfflineEngine = true,
            executedIntentSummary = "Dial ${chosen.displayName}"
        )
    }

    suspend fun executeConfirmedActionPlan(plan: PendingActionPlan): AgentExecutionResult =
        laneQueue.enqueue(LaneQueue.LANE_GATEWAY) {
            val summary = actionEngine.executeActionPlan(plan, ::setTorch)
            val reply = "সম্পন্ন হয়েছে: $summary"
            memoryManager.recordTurn("assistant", reply, "Virtual Hands", 0)
            memoryManager.logActivity("VirtualHands", "ConfirmedPlan", summary)
            AgentExecutionResult.Success(
                replyText = reply,
                providerLabel = "Virtual Hands",
                tierLabel = "LOCAL",
                tokensEstimated = 0,
                usedOfflineEngine = true,
                executedIntentSummary = summary
            )
        }

    private suspend fun finalizeAiReply(
        rawReply: String,
        provider: AIProviderConfig,
        systemContext: String,
        normalized: String,
        heavyNotice: String
    ): AgentExecutionResult {
        val parsed = actionEngine.parseAndHandleAiReply(rawReply, ::setTorch)
        val estTokens = estimateTokens(systemContext) + estimateTokens(normalized) + estimateTokens(rawReply)
        vaultManager.recordTokensUsed(estTokens)
        _lastActiveRoute.value = "${provider.name} [${provider.tier.name}]"
        memoryManager.logActivity("AIRouter", provider.tier.name, "Served via ${provider.name} (${provider.modelName})")

        if (parsed.pendingConfirmationPlan != null) {
            val promptMsg = (heavyNotice + parsed.cleanReplyText).trim()
            memoryManager.recordTurn("assistant", promptMsg, "${provider.name} (Plan)", estTokens)
            return AgentExecutionResult.NeedsActionConfirmation(
                plan = parsed.pendingConfirmationPlan,
                promptMessage = promptMsg
            )
        }

        if (!parsed.callTarget.isNullOrBlank()) {
            val contactOutcome = resolveCallByName(parsed.callTarget)
            if (contactOutcome is AgentExecutionResult.NeedsDisambiguation) {
                memoryManager.recordTurn("assistant", contactOutcome.promptMessage, provider.name, estTokens)
                return contactOutcome
            }
            if (contactOutcome is AgentExecutionResult.Success) {
                val combined = listOf(parsed.cleanReplyText, contactOutcome.replyText)
                    .filter { it.isNotBlank() }
                    .joinToString("\n\n")
                memoryManager.recordTurn("assistant", combined, provider.name, estTokens)
                return contactOutcome.copy(replyText = combined, tokensEstimated = estTokens)
            }
        }

        if (parsed.triggerDeviceScan) {
            val scanMsg = onScanDeviceIntoMemory?.invoke()
                ?: "Device memory scanner ready in Memory tab."
            val combined = listOf(parsed.cleanReplyText, scanMsg).filter { it.isNotBlank() }.joinToString("\n\n")
            memoryManager.recordTurn("assistant", combined, "${provider.name} + Scanner", estTokens)
            return AgentExecutionResult.Success(
                replyText = combined,
                providerLabel = "${provider.name} + Scanner",
                tierLabel = provider.tier.name,
                tokensEstimated = estTokens,
                executedIntentSummary = "Scanned device into Virtual Memory"
            )
        }

        val combined = buildString {
            append(heavyNotice)
            append(parsed.cleanReplyText)
            if (!parsed.actionExecutionNote.isNullOrBlank() &&
                !parsed.cleanReplyText.contains(parsed.actionExecutionNote, ignoreCase = true)
            ) {
                if (isNotBlank()) append("\n\n")
                append("[Action: ${parsed.actionExecutionNote}]")
            }
        }.trim()

        memoryManager.recordTurn("assistant", combined, provider.name, estTokens)
        return AgentExecutionResult.Success(
            replyText = combined,
            providerLabel = provider.name,
            tierLabel = provider.tier.name,
            tokensEstimated = estTokens,
            executedIntentSummary = parsed.actionExecutionNote,
            navigateToTab = parsed.navigateToTab
        )
    }

    private fun buildCompactSystemContext(
        normalizedQuery: String,
        health: com.example.sensors.DeviceHealthSnapshot,
        forLocalEngine: Boolean
    ): String {
        if (forLocalEngine) {
            return buildString {
                appendLine("You are ClawOS, a fast, helpful personal Android co-pilot owned by ${vaultManager.profile.value.ownerName}. Reply naturally and concisely in the user's language (Bengali, Banglish, or English).")
                val deviceCtx = actionEngine.buildContextSummaryForPrompt(normalizedQuery).take(450)
                if (deviceCtx.isNotBlank()) appendLine(deviceCtx)
                appendLine("To execute phone actions, end with ONE tag: <claw_action>{\"action\":\"open_app|open_settings|tap_ui|type_ui|scroll|global_nav|torch|call_contact|scan_device\",\"target\":\"...\",\"text\":\"...\"}</claw_action>")
                appendLine("Battery: ${health.batteryPercent}% | RAM Free: ${(health.ramTotalMb - health.ramUsedMb).coerceAtLeast(0)}MB")
            }
        }
        return buildString {
            appendLine(memoryManager.buildContextPromptBlock())
            val skillBlock = skillManager.resolveMatchingSkillsContext(normalizedQuery)
            if (skillBlock.isNotBlank()) {
                appendLine()
                appendLine(skillBlock.take(500))
            }
            appendLine()
            appendLine(actionEngine.buildContextSummaryForPrompt(normalizedQuery))
            appendLine()
            appendLine("## Co-Pilot & Virtual Hands")
            appendLine("Respond naturally and briskly in the owner's language (Bengali, Banglish, or English). Keep replies concise and helpful.")
            appendLine("To act on the phone, append ONE tag at the end: <claw_action>{\"action\":\"...\",\"target\":\"...\",\"package\":\"...\",\"text\":\"...\",\"direction\":\"...\",\"submit\":false,\"confirm_needed\":false,\"plan_summary\":\"...\",\"steps\":[...]}</claw_action>")
            appendLine("Actions: open_app, open_settings, tap_ui, type_ui, scroll, global_nav, dismiss_popups, torch, navigate_tab, call_contact, scan_device, open_url, multi_step.")
            appendLine("Telemetry: Bat ${health.batteryPercent}% (${health.batteryTempC}C), RAM ${health.ramUsedMb}/${health.ramTotalMb}MB, Free ${String.format("%.1f", health.storageFreeGb)}GB.")
        }
    }

    private fun buildOrderedCandidateList(requireVision: Boolean): List<AIProviderConfig> {
        val localReady = localLlmEngine?.state?.value?.modelReady == true
        val firebaseReady = ensureFirebaseInitialized(context)
        val enabled = vaultManager.providers.value.filter {
            it.enabled &&
                when (it.protocol) {
                    ProviderProtocol.LOCAL_LITERT -> localReady
                    ProviderProtocol.FIREBASE_AI -> firebaseReady
                    else -> vaultManager.getApiKey(it.id).isNotBlank()
                } &&
                (!requireVision || it.supportsVision)
        }
        val freeTier = enabled.filter { it.tier == ProviderTier.FREE }.sortedBy { it.priority }
        val paidTier = enabled.filter { it.tier == ProviderTier.PAID }.sortedBy { it.priority }
        return freeTier + paidTier
    }

    private suspend fun tryHandleDeterministicCommand(normalized: String): AgentExecutionResult? {
        val lower = normalized.lowercase().trim()

        // On-demand Phone Memory Scan
        if (lower.contains("scan my phone") || lower.contains("scan phone") || lower.contains("scan device") ||
            normalized.contains("ফোন স্ক্যান") || normalized.contains("তথ্য স্ক্যান") || normalized.contains("স্ক্যান করে সেভ")
        ) {
            val scanMsg = onScanDeviceIntoMemory?.invoke()
                ?: "Phone context scanner is ready in the Memory tab."
            return AgentExecutionResult.Success(
                replyText = scanMsg,
                providerLabel = "Phone Memory Scanner",
                tierLabel = "LOCAL",
                tokensEstimated = 0,
                usedOfflineEngine = true,
                executedIntentSummary = "Scanned phone into Virtual Memory"
            )
        }

        // Flashlight ON / OFF (EN + Banglish + Bengali)
        if (lower.contains("flashlight on") || lower.contains("torch on") || lower == "torch" ||
            normalized.contains("টর্চ অন") || normalized.contains("টর্চ জ্বালাও") ||
            normalized.contains("ফ্ল্যাশলাইট অন") || normalized.contains("লাইট অন")
        ) {
            val ok = setTorch(true)
            return AgentExecutionResult.Success(
                replyText = if (ok) "Flashlight turned ON." else "Flashlight unavailable on this camera unit.",
                providerLabel = "Hardware Controller",
                tierLabel = "LOCAL",
                tokensEstimated = 0,
                usedOfflineEngine = true
            )
        }
        if (lower.contains("flashlight off") || lower.contains("torch off") ||
            normalized.contains("টর্চ অফ") || normalized.contains("টর্চ বন্ধ") ||
            normalized.contains("ফ্ল্যাশলাইট অফ") || normalized.contains("লাইট বন্ধ")
        ) {
            val ok = setTorch(false)
            return AgentExecutionResult.Success(
                replyText = if (ok) "Flashlight turned OFF." else "Flashlight unavailable on this camera unit.",
                providerLabel = "Hardware Controller",
                tierLabel = "LOCAL",
                tokensEstimated = 0,
                usedOfflineEngine = true
            )
        }

        // Media Playback Controls
        if (lower in listOf("pause music", "play music", "play/pause", "pause media", "next song", "previous song")) {
            val keyCode = when {
                lower.contains("next") -> KeyEvent.KEYCODE_MEDIA_NEXT
                lower.contains("previous") -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            }
            dispatchMediaKey(keyCode)
            return AgentExecutionResult.Success(
                replyText = "Dispatched media control ($lower).",
                providerLabel = "Media Controller",
                tierLabel = "LOCAL",
                tokensEstimated = 0,
                usedOfflineEngine = true
            )
        }

        // Battery & Sensor Status Readout (EN + Bengali)
        if (lower.contains("battery status") || lower.contains("sensor status") || lower.contains("device health") ||
            normalized.contains("ব্যাটারি") || normalized.contains("হেলথ") || normalized.contains("চার্জ কত")
        ) {
            val h = sensorHealthManager.health.value
            val text = buildString {
                appendLine("Device Health Telemetry:")
                appendLine("• Battery: ${h.batteryPercent}% (${h.batteryTempC}°C, charging=${h.isCharging})")
                appendLine("• RAM: ${h.ramUsedMb}/${h.ramTotalMb} MB | Free Storage: ${String.format("%.1f", h.storageFreeGb)} GB")
                appendLine("• Proximity: ${if (h.isNearPocket) "NEAR (Pocket-Ready)" else "CLEAR"} | Light: ${h.ambientLightLux} lx")
                append("• Compass: ${h.compassAzimuthDeg}° ${h.compassCardinal} | Accel: ${String.format("%.2f", h.accelerationG)}G")
            }
            return AgentExecutionResult.Success(
                replyText = text,
                providerLabel = "SensorHealthManager",
                tierLabel = "LOCAL",
                tokensEstimated = 0,
                usedOfflineEngine = true
            )
        }

        // Alarm Intent
        val alarmMatch = Regex("""(?:set alarm(?: for)?|অ্যালার্ম দাও|অ্যালার্ম সেট করো)\s*(\d{1,2}):(\d{2})""").find(lower)
        if (alarmMatch != null) {
            val hour = alarmMatch.groupValues[1].toIntOrNull()?.coerceIn(0, 23) ?: 7
            val min = alarmMatch.groupValues[2].toIntOrNull()?.coerceIn(0, 59) ?: 0
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour)
                putExtra(AlarmClock.EXTRA_MINUTES, min)
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
            return AgentExecutionResult.Success(
                replyText = "Opened Alarm setup for ${String.format("%02d:%02d", hour, min)}.",
                providerLabel = "Alarm Intent",
                tierLabel = "LOCAL",
                tokensEstimated = 0,
                usedOfflineEngine = true
            )
        }

        // Google Maps Navigation Intent
        if (lower.startsWith("navigate to ") || lower.startsWith("directions to ")) {
            val dest = normalized.substringAfter(" to ").trim()
            if (dest.isNotEmpty()) {
                val uri = Uri.parse("google.navigation:q=${Uri.encode(dest)}")
                val mapIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val launched = runCatching { context.startActivity(mapIntent) }.isSuccess
                return AgentExecutionResult.Success(
                    replyText = if (launched) "Launched Google Maps navigation to $dest." else "No Maps app available to navigate to $dest.",
                    providerLabel = "Google Maps Intent",
                    tierLabel = "LOCAL",
                    tokensEstimated = 0,
                    usedOfflineEngine = true
                )
            }
        }

        // Calendar Event Intent
        if (lower.startsWith("add calendar event ") || lower.startsWith("schedule ")) {
            val title = normalized.removePrefix("add calendar event ").removePrefix("schedule ").trim()
            if (title.isNotEmpty()) {
                val calIntent = Intent(Intent.ACTION_INSERT).apply {
                    data = CalendarContract.Events.CONTENT_URI
                    putExtra(CalendarContract.Events.TITLE, title)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val launched = runCatching { context.startActivity(calIntent) }.isSuccess
                return AgentExecutionResult.Success(
                    replyText = if (launched) "Opened Calendar to schedule '$title'." else "Could not open Calendar app.",
                    providerLabel = "Calendar Intent",
                    tierLabel = "LOCAL",
                    tokensEstimated = 0,
                    usedOfflineEngine = true
                )
            }
        }

        // Gmail / Email Intent
        if (lower.startsWith("email ") || lower.startsWith("send gmail ")) {
            val body = normalized.substringAfter(" ").trim()
            val emailIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).apply {
                putExtra(Intent.EXTRA_TEXT, body)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val launched = runCatching { context.startActivity(emailIntent) }.isSuccess
            return AgentExecutionResult.Success(
                replyText = if (launched) "Opened Gmail / Email composer." else "No email client installed.",
                providerLabel = "Gmail Intent",
                tierLabel = "LOCAL",
                tokensEstimated = 0,
                usedOfflineEngine = true
            )
        }

        // Quick direct Virtual Hands / App / Settings Launch (only short, direct commands without analytical questions)
        val isShortDirect = !normalized.contains("?") && !normalized.contains("কীভাবে") &&
            !normalized.contains("কিভাবে") && !normalized.contains("পরামর্শ") &&
            normalized.split(Regex("\\s+")).size <= 4

        if (isShortDirect) {
            val acc = com.example.accessibility.AgentAccessibilityService.instance
            when {
                lower in listOf("go back", "back", "ব্যাক", "ব্যাক করো", "পিছনে যাও") -> {
                    val ok = acc?.performNavigationAction("back") ?: false
                    return AgentExecutionResult.Success(
                        replyText = if (ok) "ব্যাক করা হয়েছে।" else "Accessibility চালু করলে ব্যাক বাটন কাজ করবে।",
                        providerLabel = "Virtual Hands",
                        tierLabel = "LOCAL",
                        tokensEstimated = 0,
                        usedOfflineEngine = true
                    )
                }
                lower in listOf("go home", "home", "হোম", "হোমে যাও") -> {
                    val ok = acc?.performNavigationAction("home") ?: false
                    return AgentExecutionResult.Success(
                        replyText = if (ok) "হোম স্ক্রিনে যাওয়া হয়েছে।" else "Accessibility চালু করলে হোম নেভিগেশন কাজ করবে।",
                        providerLabel = "Virtual Hands",
                        tierLabel = "LOCAL",
                        tokensEstimated = 0,
                        usedOfflineEngine = true
                    )
                }
                lower in listOf("scroll down", "নিচে স্ক্রল", "নিচে নামো") -> {
                    val ok = acc?.performScroll("down") ?: false
                    return AgentExecutionResult.Success(
                        replyText = if (ok) "নিচে স্ক্রল করা হয়েছে।" else "স্ক্রল করতে Accessibility চালু করুন।",
                        providerLabel = "Virtual Hands",
                        tierLabel = "LOCAL",
                        tokensEstimated = 0,
                        usedOfflineEngine = true
                    )
                }
                lower in listOf("scroll up", "উপরে স্ক্রল", "উপরে উঠো") -> {
                    val ok = acc?.performScroll("up") ?: false
                    return AgentExecutionResult.Success(
                        replyText = if (ok) "উপরে স্ক্রল করা হয়েছে।" else "স্ক্রল করতে Accessibility চালু করুন।",
                        providerLabel = "Virtual Hands",
                        tierLabel = "LOCAL",
                        tokensEstimated = 0,
                        usedOfflineEngine = true
                    )
                }
                lower in listOf("open settings", "settings", "সেটিংস খোলো", "সেটিংস ওপেন করো") -> {
                    val (_, note) = actionEngine.openSystemSettings("main")
                    return AgentExecutionResult.Success(
                        replyText = "সেটিংস খোলা হয়েছে।",
                        providerLabel = "Settings Launcher",
                        tierLabel = "LOCAL",
                        tokensEstimated = 0,
                        usedOfflineEngine = true,
                        executedIntentSummary = note
                    )
                }
                lower.startsWith("open ") || lower.startsWith("launch ") ||
                    normalized.endsWith(" খোলো") || normalized.endsWith(" ওপেন করো") ||
                    normalized.startsWith("খোলো ") -> {
                    val appTarget = normalized
                        .removePrefix("open ").removePrefix("Open ")
                        .removePrefix("launch ").removePrefix("Launch ")
                        .removePrefix("খোলো ")
                        .removeSuffix(" খোলো").removeSuffix(" ওপেন করো")
                        .trim()
                    if (appTarget.isNotBlank()) {
                        if (appTarget.contains("setting", ignoreCase = true) || appTarget.contains("সেটিংস")) {
                            val (_, note) = actionEngine.openSystemSettings(appTarget)
                            return AgentExecutionResult.Success(
                                replyText = note,
                                providerLabel = "Settings Launcher",
                                tierLabel = "LOCAL",
                                tokensEstimated = 0,
                                usedOfflineEngine = true
                            )
                        }
                        val (ok, note) = actionEngine.openApp(appTarget)
                        if (ok) {
                            return AgentExecutionResult.Success(
                                replyText = "$appTarget খোলা হয়েছে, বস।",
                                providerLabel = "App Launcher",
                                tierLabel = "LOCAL",
                                tokensEstimated = 0,
                                usedOfflineEngine = true,
                                executedIntentSummary = note
                            )
                        }
                    }
                }
            }
        }

        // Smart Call + Contact Disambiguation + Permanent Relation Learning
        val callTarget = when {
            lower.startsWith("call ") -> normalized.substringAfter(" ").trim()
            normalized.startsWith("কল ") -> normalized.removePrefix("কল ").trim()
            normalized.startsWith("ফোন করো ") -> normalized.removePrefix("ফোন করো ").trim()
            else -> ""
        }
        if (callTarget.isNotEmpty()) {
            return resolveCallByName(callTarget)
        }

        // Sub-10ms Fast Natural Command Dispatcher (multi-word Bengali/Banglish/English device actions)
        val fastHit = actionEngine.tryExecuteFastNaturalAction(normalized)
        if (fastHit != null) {
            return AgentExecutionResult.Success(
                replyText = fastHit.first,
                providerLabel = "Fast Local Action (<10ms)",
                tierLabel = "LOCAL",
                tokensEstimated = 0,
                usedOfflineEngine = true,
                executedIntentSummary = fastHit.second
            )
        }

        return null
    }

    private fun resolveCallByName(target: String): AgentExecutionResult {
        val learned = memoryManager.lookupLearnedRelation(target)
        if (learned != null) {
            val launched = launchPhoneCallOrDialer(learned.phoneNumber)
            return AgentExecutionResult.Success(
                replyText = "${if (launched) "Calling" else "Dialing"} ${learned.displayName} (${learned.phoneNumber}) from learned relation in MEMORY.md.",
                providerLabel = "MEMORY.md + Dialer",
                tierLabel = "LOCAL",
                tokensEstimated = 0,
                usedOfflineEngine = true,
                executedIntentSummary = "Call ${learned.displayName}"
            )
        }

        val candidates = memoryManager.searchDeviceContacts(target)
        return when {
            candidates.size > 1 -> {
                val pending = PendingDisambiguation(
                    queryTerm = target,
                    actionVerb = "Call",
                    candidates = candidates
                )
                AgentExecutionResult.NeedsDisambiguation(
                    disambiguation = pending,
                    promptMessage = "Boss, I found ${candidates.size} contacts matching '$target'. Which one should I call?"
                )
            }
            candidates.size == 1 -> {
                val single = candidates.first()
                val pending = PendingDisambiguation(
                    queryTerm = target,
                    actionVerb = "Call",
                    candidates = candidates,
                    awaitingRelationConfirmation = single
                )
                AgentExecutionResult.NeedsDisambiguation(
                    disambiguation = pending,
                    promptMessage = "Found ${single.displayName} (${single.phoneNumber}). Confirm call & optionally save permanent relation in MEMORY.md."
                )
            }
            else -> {
                AgentExecutionResult.Success(
                    replyText = "No contact matching '$target' found (ensure Contacts permission is granted in Health tab).",
                    providerLabel = "Contacts Resolver",
                    tierLabel = "LOCAL",
                    tokensEstimated = 0,
                    usedOfflineEngine = true
                )
            }
        }
    }

    private fun buildOfflineFallbackReply(normalized: String): String {
        return buildString {
            appendLine("Offline Basic Mode is active (internet unavailable or forced offline).")
            appendLine("Available deterministic commands right now:")
            appendLine("• 'Call Abbu' / 'Call <contact>' (with smart disambiguation)")
            appendLine("• 'Flashlight on' / 'Flashlight off'")
            appendLine("• 'Set alarm 07:30'")
            appendLine("• 'Play/Pause music' / 'Next song'")
            appendLine("• 'Battery status' / 'Sensor status'")
            append("• 'Navigate to <place>' / 'Schedule <event>'")
        }
    }

    private fun needsWebGrounding(text: String): Boolean {
        val lower = text.lowercase()
        val keywords = listOf(
            "price", "fare", "bus", "train", "dhaka", "khulna", "schedule",
            "weather", "news", "latest", "today", "score", "route", "ticket"
        )
        return keywords.any { lower.contains(it) }
    }

    private suspend fun invokeFirebaseAiText(
        provider: AIProviderConfig,
        systemPrompt: String,
        userMessage: String
    ): String {
        val primaryName = provider.modelName.ifBlank { "gemini-4-hydrogen" }
        val primary = createFirebaseModel(
            modelName = primaryName,
            level = thinkingLevelForModel(primaryName),
            systemInstructionText = systemPrompt
        )
        val fallback = createFirebaseModel(
            modelName = "gemini-3.5-flash-lite",
            level = ThinkingLevel.MINIMAL,
            systemInstructionText = systemPrompt
        )
        val buffer = StringBuilder()
        runFirebaseWithFallback(primary = primary, fallback = fallback) { model ->
            buffer.setLength(0)
            model.generateContentStream(userMessage).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                }
            }
        }
        val text = buffer.toString().trim()
        if (text.isBlank()) error("Firebase AI returned an empty response.")
        return text
    }

    private suspend fun invokeFirebaseAiVision(
        provider: AIProviderConfig,
        prompt: String,
        base64Image: String
    ): String {
        val imageBytes = Base64.decode(base64Image, Base64.DEFAULT)
        val bitmap = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)
            ?: error("Could not decode image frame for Vision AI.")
        val primary = if (provider.modelName == "gemini-4-hydrogen" || provider.modelName.isBlank()) {
            primaryFirebaseModel
        } else {
            createFirebaseModel(provider.modelName, thinkingLevelForModel(provider.modelName))
        }
        val multimodalPrompt = content {
            image(bitmap)
            text(prompt)
        }
        val buffer = StringBuilder()
        runFirebaseWithFallback(primary = primary, fallback = fallbackFirebaseModel) { model ->
            buffer.setLength(0)
            model.generateContentStream(multimodalPrompt).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                }
            }
        }
        val text = buffer.toString().trim()
        if (text.isBlank()) error("Firebase AI Vision returned an empty response.")
        return text
    }

    private fun invokeProvider(
        provider: AIProviderConfig,
        apiKey: String,
        systemPrompt: String,
        userMessage: String,
        useSearchGrounding: Boolean
    ): Result<String> = runCatching {
        when (provider.protocol) {
            ProviderProtocol.LOCAL_LITERT -> error("Handled via LocalLlmEngine")
            ProviderProtocol.FIREBASE_AI -> error("Use invokeFirebaseAiText for Firebase AI Logic")
            ProviderProtocol.GEMINI -> callGemini(provider, apiKey, systemPrompt, userMessage, useSearchGrounding)
            ProviderProtocol.OPENAI_COMPAT,
            ProviderProtocol.HUGGINGFACE -> callOpenAICompat(provider, apiKey, systemPrompt, userMessage)
            ProviderProtocol.ANTHROPIC -> callAnthropic(provider, apiKey, systemPrompt, userMessage)
        }
    }

    private fun callGemini(
        provider: AIProviderConfig,
        apiKey: String,
        systemPrompt: String,
        userMessage: String,
        useSearchGrounding: Boolean
    ): String {
        val cleanBase = provider.baseUrl.trimEnd('/')
        val candidateModels = listOf(
            provider.modelName,
            "gemini-2.5-flash",
            "gemini-2.5-flash-lite",
            "gemini-2.0-flash"
        ).map { it.trim() }.filter { it.isNotBlank() }.distinct()

        val errors = mutableListOf<String>()
        for (modelId in candidateModels) {
            val url = "$cleanBase/models/$modelId:generateContent?key=$apiKey"
            val payload = JSONObject().apply {
                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
                })
                put("contents", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().put("text", userMessage)))
                }))
                if (useSearchGrounding) {
                    put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
                }
            }
            val req = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()

            for (attempt in 0..1) {
                var retrySameModel = false
                client.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val apiMsg = extractJsonErrorMessage(raw)
                        if (resp.code in listOf(429, 503) && attempt == 0) {
                            retrySameModel = true
                            return@use
                        }
                        errors.add("$modelId -> HTTP ${resp.code}${if (apiMsg.isNotBlank()) " ($apiMsg)" else ""}")
                        if (resp.code in listOf(404, 429, 500, 502, 503, 504)) {
                            return@use
                        }
                        error("HTTP ${resp.code}: ${apiMsg.ifBlank { raw.take(180) }}")
                    }
                    val json = JSONObject(raw)
                    val candidates = json.optJSONArray("candidates") ?: error("Empty Gemini candidates")
                    val first = candidates.getJSONObject(0)
                    val parts = first.getJSONObject("content").getJSONArray("parts")
                    val sb = StringBuilder()
                    for (i in 0 until parts.length()) {
                        val part = parts.getJSONObject(i)
                        if (part.has("text")) sb.append(part.getString("text"))
                    }
                    val text = sb.toString().trim()
                    if (text.isBlank()) error("Blank Gemini response")
                    return text
                }
                if (retrySameModel) {
                    runCatching { Thread.sleep(750L) }
                } else {
                    break
                }
            }
        }
        error("Gemini models busy (${errors.joinToString("; ")})")
    }

    private fun extractJsonErrorMessage(raw: String): String {
        return runCatching {
            val obj = JSONObject(raw)
            val errObj = obj.optJSONObject("error")
            errObj?.optString("message").orEmpty().ifBlank { obj.optString("message") }
        }.getOrDefault("").take(140)
    }

    private fun callOpenAICompat(
        provider: AIProviderConfig,
        apiKey: String,
        systemPrompt: String,
        userMessage: String
    ): String {
        val cleanBase = provider.baseUrl.trimEnd('/')
        val url = "$cleanBase/chat/completions"
        val payload = JSONObject().apply {
            put("model", provider.modelName)
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", systemPrompt))
                put(JSONObject().put("role", "user").put("content", userMessage))
            })
            put("temperature", 0.5)
        }
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("HTTP ${resp.code}: ${raw.take(200)}")
            }
            val json = JSONObject(raw)
            val choices = json.optJSONArray("choices") ?: error("No choices in response")
            val msg = choices.getJSONObject(0).getJSONObject("message").getString("content").trim()
            if (msg.isBlank()) error("Empty assistant message")
            return msg
        }
    }

    private fun callAnthropic(
        provider: AIProviderConfig,
        apiKey: String,
        systemPrompt: String,
        userMessage: String
    ): String {
        val cleanBase = provider.baseUrl.trimEnd('/')
        val url = "$cleanBase/messages"
        val payload = JSONObject().apply {
            put("model", provider.modelName)
            put("max_tokens", 1024)
            put("system", systemPrompt)
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "user").put("content", userMessage))
            })
        }
        val req = Request.Builder()
            .url(url)
            .header("x-api-key", apiKey)
            .header("anthropic-version", "2023-06-01")
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("HTTP ${resp.code}: ${raw.take(200)}")
            }
            val json = JSONObject(raw)
            val content = json.optJSONArray("content") ?: error("Empty Anthropic content")
            val sb = StringBuilder()
            for (i in 0 until content.length()) {
                val block = content.getJSONObject(i)
                if (block.optString("type") == "text") {
                    sb.append(block.optString("text"))
                }
            }
            val text = sb.toString().trim()
            if (text.isBlank()) error("Empty Anthropic text")
            return text
        }
    }

    private fun setTorch(enabled: Boolean): Boolean {
        return runCatching {
            val camManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = camManager.cameraIdList.firstOrNull { id ->
                camManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return false
            camManager.setTorchMode(cameraId, enabled)
            torchEnabled = enabled
            true
        }.getOrDefault(false)
    }

    private fun dispatchMediaKey(keyCode: Int) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    private fun launchPhoneCallOrDialer(number: String): Boolean {
        val clean = number.replace(Regex("[^0-9+*#]"), "")
        val callGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED
        val action = if (callGranted) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val intent = Intent(action, Uri.parse("tel:$clean")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
        return callGranted
    }

    fun getFirstGeminiKey(): String? {
        val gemini = vaultManager.providers.value.firstOrNull {
            it.enabled && it.protocol == ProviderProtocol.GEMINI && vaultManager.getApiKey(it.id).isNotBlank()
        } ?: return null
        return vaultManager.getApiKey(gemini.id)
    }

    suspend fun analyzeVisionBase64(
        prompt: String,
        base64Image: String,
        mimeType: String = "image/jpeg",
        bypassMobileDataGuardOnce: Boolean = false
    ): Result<String> = laneQueue.enqueue(LaneQueue.LANE_GATEWAY) {
        runCatching {
            val profile = vaultManager.profile.value
            val net = getNetworkStatus()
            if (profile.offlineModeForced || !net.isOnline) {
                error("Vision AI requires an active internet connection.")
            }
            if (!vaultManager.isWithinDailyTokenBudget()) {
                error("Daily API token budget reached.")
            }
            if (profile.mobileDataGuardEnabled && net.isCellular && !net.isWifi && !bypassMobileDataGuardOnce) {
                error("Mobile Data Guard paused Vision upload while off Wi-Fi.")
            }
            if (sensorHealthManager.health.value.pauseHeavyMediaTasks) {
                error("Battery below 15% (not charging): heavy Vision task paused.")
            }

            val visionProviders = buildOrderedCandidateList(requireVision = true)
            if (visionProviders.isEmpty()) {
                error("No Vision-capable AI provider has an API key configured.")
            }

            var lastErr: Throwable? = null
            for (provider in visionProviders) {
                if (provider.protocol == ProviderProtocol.FIREBASE_AI) {
                    try {
                        val reply = invokeFirebaseAiVision(provider, prompt, base64Image)
                        val estTokens = estimateTokens(prompt) + 650 + estimateTokens(reply)
                        vaultManager.recordTokensUsed(estTokens)
                        memoryManager.logActivity("AIRouterVision", provider.tier.name, "Vision served via ${provider.name}")
                        _lastActiveRoute.value = "${provider.name} Vision [${provider.tier.name}]"
                        return@runCatching reply
                    } catch (e: TimeoutCancellationException) {
                        Log.e(TAG, "Firebase AI Vision timed out", e)
                        lastErr = e
                        continue
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "Firebase AI Vision failed; continuing failover", e)
                        lastErr = e
                        continue
                    }
                }

                val apiKey = vaultManager.getApiKey(provider.id)
                val attempt = withContext(Dispatchers.IO) {
                    runCatching {
                        when (provider.protocol) {
                            ProviderProtocol.LOCAL_LITERT -> error("Vision unsupported on text-only LiteRT model")
                            ProviderProtocol.FIREBASE_AI -> error("Handled above")
                            ProviderProtocol.GEMINI -> callGeminiVision(provider, apiKey, prompt, base64Image, mimeType)
                            ProviderProtocol.OPENAI_COMPAT,
                            ProviderProtocol.HUGGINGFACE -> callOpenAIVision(provider, apiKey, prompt, base64Image, mimeType)
                            ProviderProtocol.ANTHROPIC -> callAnthropicVision(provider, apiKey, prompt, base64Image, mimeType)
                        }
                    }
                }
                if (attempt.isSuccess) {
                    val reply = attempt.getOrThrow()
                    val estTokens = estimateTokens(prompt) + 650 + estimateTokens(reply)
                    vaultManager.recordTokensUsed(estTokens)
                    memoryManager.logActivity("AIRouterVision", provider.tier.name, "Vision served via ${provider.name}")
                    _lastActiveRoute.value = "${provider.name} Vision [${provider.tier.name}]"
                    return@runCatching reply
                } else {
                    lastErr = attempt.exceptionOrNull()
                }
            }
            throw (lastErr ?: IllegalStateException("All Vision providers failed."))
        }
    }

    private fun callGeminiVision(
        provider: AIProviderConfig,
        apiKey: String,
        prompt: String,
        base64Image: String,
        mimeType: String
    ): String {
        val cleanBase = provider.baseUrl.trimEnd('/')
        val candidateModels = listOf(
            provider.modelName,
            "gemini-2.5-flash",
            "gemini-2.5-flash-lite",
            "gemini-2.0-flash"
        ).map { it.trim() }.filter { it.isNotBlank() }.distinct()
        var lastError = "Vision failed"
        for (modelId in candidateModels) {
            val url = "$cleanBase/models/$modelId:generateContent?key=$apiKey"
            val payload = JSONObject().apply {
                put("contents", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().apply {
                        put(JSONObject().put("text", prompt))
                        put(JSONObject().put("inlineData", JSONObject().apply {
                            put("mimeType", mimeType)
                            put("data", base64Image)
                        }))
                    })
                }))
            }
            val req = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    lastError = "HTTP ${resp.code}: ${raw.take(200)}"
                    if (resp.code in listOf(404, 429, 500, 502, 503, 504)) {
                        return@use
                    }
                    error(lastError)
                }
                val json = JSONObject(raw)
                val parts = json.getJSONArray("candidates").getJSONObject(0)
                    .getJSONObject("content").getJSONArray("parts")
                return (0 until parts.length()).joinToString("") { parts.getJSONObject(it).optString("text") }.trim()
            }
        }
        error(lastError)
    }

    private fun callOpenAIVision(
        provider: AIProviderConfig,
        apiKey: String,
        prompt: String,
        base64Image: String,
        mimeType: String
    ): String {
        val cleanBase = provider.baseUrl.trimEnd('/')
        val url = "$cleanBase/chat/completions"
        val payload = JSONObject().apply {
            put("model", provider.modelName)
            put("messages", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("content", JSONArray().apply {
                    put(JSONObject().put("type", "text").put("text", prompt))
                    put(JSONObject().put("type", "image_url").put("image_url", JSONObject().apply {
                        put("url", "data:$mimeType;base64,$base64Image")
                    }))
                })
            }))
        }
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("HTTP ${resp.code}: ${raw.take(200)}")
            val json = JSONObject(raw)
            return json.getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content").trim()
        }
    }

    private fun callAnthropicVision(
        provider: AIProviderConfig,
        apiKey: String,
        prompt: String,
        base64Image: String,
        mimeType: String
    ): String {
        val cleanBase = provider.baseUrl.trimEnd('/')
        val url = "$cleanBase/messages"
        val payload = JSONObject().apply {
            put("model", provider.modelName)
            put("max_tokens", 1024)
            put("messages", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("content", JSONArray().apply {
                    put(JSONObject().put("type", "image").put("source", JSONObject().apply {
                        put("type", "base64")
                        put("media_type", mimeType)
                        put("data", base64Image)
                    }))
                    put(JSONObject().put("type", "text").put("text", prompt))
                })
            }))
        }
        val req = Request.Builder()
            .url(url)
            .header("x-api-key", apiKey)
            .header("anthropic-version", "2023-06-01")
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("HTTP ${resp.code}: ${raw.take(200)}")
            val json = JSONObject(raw)
            val arr = json.getJSONArray("content")
            return (0 until arr.length()).joinToString("") {
                val b = arr.getJSONObject(it)
                if (b.optString("type") == "text") b.optString("text") else ""
            }.trim()
        }
    }

    private fun estimateTokens(text: String): Int = (text.length / 4).coerceAtLeast(1)
}
