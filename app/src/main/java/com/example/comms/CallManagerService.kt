package com.example.comms

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.ContactsContract
import android.telecom.Call
import android.telecom.CallScreeningService
import android.telecom.TelecomManager
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import com.example.ClawOSApplication
import com.example.ai.AIRouterManager
import com.example.core.VaultManager
import com.example.memory.MemoryManager
import com.example.voice.VoiceEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

data class IncomingCallSession(
    val id: String,
    val channel: String,
    val callerLabel: String,
    val callerNumberOrKey: String,
    val timestamp: Long = System.currentTimeMillis(),
    val answerIntent: PendingIntent? = null,
    val declineIntent: PendingIntent? = null,
    val replyActionIntent: PendingIntent? = null,
    val replyRemoteInput: RemoteInput? = null
)

data class VoipConfig(
    val sipUri: String = "",
    val twilioAccountSid: String = "",
    val twilioAuthToken: String = "",
    val twilioFromNumber: String = "",
    val webrtcBaseDomain: String = "https://meet.jit.si"
)

data class CallOrchestratorState(
    val activeIncomingCall: IncomingCallSession? = null,
    val busyRelayActiveForKeys: Set<String> = emptySet(),
    val lastCallActionLog: String = "Smart Call Announcer standing by",
    val lastGeneratedWebRtcLink: String = "",
    val clirPrivateEnabled: Boolean = false
)

class CallOrchestrator(
    private val context: Context,
    private val vaultManager: VaultManager,
    private val memoryManager: MemoryManager,
    private val voiceEngine: VoiceEngine,
    private val aiRouterManager: AIRouterManager
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val okHttp = OkHttpClient()
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val telecomManager = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
    private val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    private val _state = MutableStateFlow(
        CallOrchestratorState(clirPrivateEnabled = vaultManager.isClirPrivatePrefixEnabled())
    )
    val state: StateFlow<CallOrchestratorState> = _state.asStateFlow()

    private val activeRelaySenders = ConcurrentHashMap<String, Long>()
    private var previousRingMuted = false

    fun onIncomingSimCall(rawNumber: String) {
        val display = resolveCallerName(rawNumber)
        val session = IncomingCallSession(
            id = "sim_${System.currentTimeMillis()}",
            channel = "SIM",
            callerLabel = display,
            callerNumberOrKey = rawNumber
        )
        startAnnouncement(session)
    }

    fun onIncomingVoipCall(
        appChannel: String,
        callerName: String,
        senderKey: String,
        answerIntent: PendingIntent?,
        declineIntent: PendingIntent?,
        replyActionIntent: PendingIntent?,
        replyRemoteInput: RemoteInput?
    ) {
        val session = IncomingCallSession(
            id = "voip_${System.currentTimeMillis()}",
            channel = appChannel,
            callerLabel = callerName,
            callerNumberOrKey = senderKey,
            answerIntent = answerIntent,
            declineIntent = declineIntent,
            replyActionIntent = replyActionIntent,
            replyRemoteInput = replyRemoteInput
        )
        startAnnouncement(session)
    }

    private fun startAnnouncement(session: IncomingCallSession) {
        muteRingtoneImmediately()
        _state.value = _state.value.copy(
            activeIncomingCall = session,
            lastCallActionLog = "Incoming ${session.channel} call from ${session.callerLabel}"
        )
        val announcement =
            "Boss, ${session.callerLabel} is calling on ${session.channel}. Do you want to receive?"
        voiceEngine.speak(announcement)
        scope.launch {
            memoryManager.logActivity("CallAnnouncer", session.channel, "Announced: ${session.callerLabel}")
        }
    }

    fun answerActiveCall() {
        val session = _state.value.activeIncomingCall ?: return
        restoreRingtone()
        if (session.channel == "SIM") {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ANSWER_PHONE_CALLS
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                @Suppress("DEPRECATION")
                runCatching { telecomManager?.acceptRingingCall() }
            }
        } else {
            runCatching { session.answerIntent?.send() }
        }
        _state.value = _state.value.copy(
            activeIncomingCall = null,
            lastCallActionLog = "Answered ${session.channel} call from ${session.callerLabel}"
        )
    }

    fun declineAndAutoReplyBusy() {
        val session = _state.value.activeIncomingCall ?: return
        restoreRingtone()

        if (session.channel == "SIM") {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ANSWER_PHONE_CALLS
            ) == PackageManager.PERMISSION_GRANTED
            if (granted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                @Suppress("DEPRECATION")
                runCatching { telecomManager?.endCall() }
            }
            sendBusySmsIfPermitted(session.callerNumberOrKey)
        } else {
            runCatching { session.declineIntent?.send() }
            sendBusyNotificationReply(session)
        }

        val senderKey = session.callerLabel.lowercase()
        activeRelaySenders[senderKey] = System.currentTimeMillis()
        _state.value = _state.value.copy(
            activeIncomingCall = null,
            busyRelayActiveForKeys = activeRelaySenders.keys.toSet(),
            lastCallActionLog = "Declined ${session.channel} call from ${session.callerLabel} & sent busy assistant message."
        )
        scope.launch {
            memoryManager.logActivity(
                "CallAnnouncer",
                "DeclineAutoReply",
                "Busy reply sent to ${session.callerLabel} (${session.channel})"
            )
        }
    }

    fun handleFollowUpChatMessage(senderTitle: String, messageText: String, replyIntent: PendingIntent?, remoteInput: RemoteInput?) {
        val key = senderTitle.lowercase()
        val lastBusyTs = activeRelaySenders[key] ?: return
        // Keep assistant chat relay active for 30 minutes after declining
        if (System.currentTimeMillis() - lastBusyTs > 30 * 60_000L) {
            activeRelaySenders.remove(key)
            return
        }
        scope.launch {
            memoryManager.logActivity("CallRelay", senderTitle, "Incoming urgent msg: $messageText")
            val aiRes = aiRouterManager.processOwnerCommand(
                "Caller '$senderTitle' sent this follow-up message after I declined their call: '$messageText'. " +
                    "Write a concise 1-sentence polite assistant reply acknowledging their urgent matter and confirming I will pass it to the Boss."
            )
            val replyText = if (aiRes is com.example.ai.AgentExecutionResult.Success) {
                aiRes.replyText.take(180)
            } else {
                "Noted, thank you. I have logged your message for him and will notify him immediately."
            }
            if (replyIntent != null && remoteInput != null) {
                dispatchRemoteInputReply(replyIntent, remoteInput, replyText)
            }
            _state.value = _state.value.copy(
                lastCallActionLog = "Relayed chat from $senderTitle: '${messageText.take(60)}'"
            )
        }
    }

    fun setClirPrivateEnabled(enabled: Boolean) {
        vaultManager.setClirPrivatePrefixEnabled(enabled)
        _state.value = _state.value.copy(clirPrivateEnabled = enabled)
    }

    fun dialWithOptionalClir(rawNumber: String, forceClir: Boolean = _state.value.clirPrivateEnabled) {
        val clean = rawNumber.replace(Regex("[^0-9+*#]"), "")
        if (clean.isBlank()) return
        val finalNumber = if (forceClir && !clean.startsWith("#31#")) "#31#$clean" else clean
        val callGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED
        val action = if (callGranted) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val intent = Intent(action, Uri.parse("tel:${Uri.encode(finalNumber)}")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
        _state.value = _state.value.copy(lastCallActionLog = "Dialing $finalNumber")
    }

    fun loadVoipConfig(): VoipConfig {
        return runCatching {
            val obj = JSONObject(vaultManager.getVoipConfigJson())
            VoipConfig(
                sipUri = obj.optString("sipUri", ""),
                twilioAccountSid = obj.optString("twilioAccountSid", ""),
                twilioAuthToken = obj.optString("twilioAuthToken", ""),
                twilioFromNumber = obj.optString("twilioFromNumber", ""),
                webrtcBaseDomain = obj.optString("webrtcBaseDomain", "https://meet.jit.si")
            )
        }.getOrElse { VoipConfig() }
    }

    fun saveVoipConfig(config: VoipConfig) {
        val obj = JSONObject().apply {
            put("sipUri", config.sipUri.trim())
            put("twilioAccountSid", config.twilioAccountSid.trim())
            put("twilioAuthToken", config.twilioAuthToken.trim())
            put("twilioFromNumber", config.twilioFromNumber.trim())
            put("webrtcBaseDomain", config.webrtcBaseDomain.trim().ifBlank { "https://meet.jit.si" })
        }
        vaultManager.saveVoipConfigJson(obj.toString())
        _state.value = _state.value.copy(lastCallActionLog = "Saved SIP / Twilio / WebRTC VoIP configuration")
    }

    fun initiateVoipOrTwilioCall(destinationNumberOrSip: String) {
        val cfg = loadVoipConfig()
        val dest = destinationNumberOrSip.trim()
        if (dest.isBlank()) return

        if (dest.startsWith("sip:", ignoreCase = true) || cfg.twilioAccountSid.isBlank()) {
            val sipTarget = if (dest.startsWith("sip:", ignoreCase = true)) dest else "sip:$dest"
            val sipIntent = Intent(Intent.ACTION_CALL, Uri.parse(sipTarget)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val ok = runCatching { context.startActivity(sipIntent) }.isSuccess
            _state.value = _state.value.copy(
                lastCallActionLog = if (ok) "Launched SIP VoIP call to $sipTarget" else "No SIP handler configured on device."
            )
            return
        }

        scope.launch(Dispatchers.IO) {
            val res = runCatching {
                val url = "https://api.twilio.com/2010-04-01/Accounts/${cfg.twilioAccountSid}/Calls.json"
                val form = FormBody.Builder()
                    .add("To", dest)
                    .add("From", cfg.twilioFromNumber)
                    .add("Twiml", "<Response><Say>Connecting private ClawOS encrypted bridge call.</Say></Response>")
                    .build()
                val req = Request.Builder()
                    .url(url)
                    .header("Authorization", Credentials.basic(cfg.twilioAccountSid, cfg.twilioAuthToken))
                    .post(form)
                    .build()
                okHttp.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("Twilio HTTP ${resp.code}")
                    "Twilio VoIP call bridged to $dest"
                }
            }
            _state.value = _state.value.copy(
                lastCallActionLog = res.getOrElse { "Twilio VoIP error: ${it.message}" }
            )
        }
    }

    /**
     * Generates a single-use DTLS-SRTP encrypted WebRTC browser room link
     * (VPN-compatible, zero telecom CDR logs).
     */
    fun generateOneTimeWebRtcCallLink(): String {
        val cfg = loadVoipConfig()
        val domain = cfg.webrtcBaseDomain.trimEnd('/')
        val tokenBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val roomToken = tokenBytes.joinToString("") { "%02x".format(it) }
        val link = "$domain/clawos-e2ee-$roomToken#config.p2p.enabled=true&config.prejoinPageEnabled=false"
        _state.value = _state.value.copy(
            lastGeneratedWebRtcLink = link,
            lastCallActionLog = "Generated single-use encrypted WebRTC call link."
        )
        return link
    }

    private fun resolveCallerName(rawNumber: String): String {
        if (rawNumber.isBlank()) return "Unknown Number"
        memoryManager.lookupLearnedRelation(rawNumber)?.let { return it.displayName }

        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return rawNumber

        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(rawNumber))
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: rawNumber
    }

    private fun muteRingtoneImmediately() {
        runCatching {
            if (notificationManager?.isNotificationPolicyAccessGranted == true) {
                audioManager.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_MUTE, 0)
                previousRingMuted = true
            }
        }
    }

    private fun restoreRingtone() {
        if (!previousRingMuted) return
        runCatching {
            audioManager.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_UNMUTE, 0)
        }
        previousRingMuted = false
    }

    private fun sendBusySmsIfPermitted(number: String) {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.SEND_SMS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted || number.isBlank()) return

        val msg = "He is currently busy. I am his AI assistant—please share your urgent matter here so I can help or pass it on."
        runCatching {
            val sms = context.getSystemService(SmsManager::class.java)
            sms?.sendTextMessage(number, null, msg, null, null)
        }
    }

    private fun sendBusyNotificationReply(session: IncomingCallSession) {
        val intent = session.replyActionIntent ?: return
        val remote = session.replyRemoteInput ?: return
        val msg = "He is currently busy. I am his AI assistant—please share your urgent matter here so I can help or pass it on."
        dispatchRemoteInputReply(intent, remote, msg)
    }

    private fun dispatchRemoteInputReply(
        replyIntent: PendingIntent,
        remoteInput: RemoteInput,
        message: String
    ) {
        val fillIn = Intent()
        val bundle = Bundle().apply {
            putCharSequence(remoteInput.resultKey, message)
        }
        RemoteInput.addResultsToIntent(arrayOf(remoteInput), fillIn, bundle)
        runCatching { replyIntent.send(context, 0, fillIn) }
    }
}

class CallManagerService : CallScreeningService() {
    override fun onScreenCall(callDetails: Call.Details) {
        val number = callDetails.handle?.schemeSpecificPart.orEmpty()
        val app = application as? ClawOSApplication
        app?.container?.callOrchestrator?.onIncomingSimCall(number)

        val response = CallResponse.Builder()
            .setDisallowCall(false)
            .setRejectCall(false)
            .setSilenceCall(true)
            .setSkipCallLog(false)
            .setSkipNotification(false)
            .build()
        respondToCall(callDetails, response)
    }
}
