package com.example.comms

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.example.ClawOSApplication
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class ClawNotificationListenerService : NotificationListenerService() {

    companion object {
        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val SMS_PACKAGES = setOf(
            "com.google.android.apps.messaging",
            "com.android.mms",
            "com.transsion.mms",
            "com.samsung.android.messaging"
        )

        private val VOIP_APP_LABELS = mapOf(
            "com.whatsapp" to "WhatsApp",
            "com.whatsapp.w4b" to "WhatsApp Business",
            "com.imo.android.imoim" to "IMO",
            "com.facebook.orca" to "Messenger"
        )
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        _isConnected.value = true
    }

    override fun onListenerDisconnected() {
        _isConnected.value = false
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notif = sbn?.notification ?: return
        val pkg = sbn.packageName.orEmpty()
        if (pkg == packageName) return
        val extras = notif.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val fullText = listOf(text, bigText).firstOrNull { it.isNotBlank() }.orEmpty()

        val app = application as? ClawOSApplication ?: return

        // 1. Auto-read SMS OTP for StealthWebViewManager
        if (pkg in SMS_PACKAGES || fullText.contains("otp", ignoreCase = true) ||
            fullText.contains("verification code", ignoreCase = true)
        ) {
            val otpMatch = Regex("""\b(\d{4,8})\b""").find(fullText)
            if (otpMatch != null) {
                app.container.stealthWebViewManager.onIncomingOtpReceived(otpMatch.groupValues[1])
            }
        }

        // 2. Detect VoIP Calls & Follow-Up Chat Relay on WhatsApp / IMO / Messenger
        val channelName = VOIP_APP_LABELS[pkg] ?: return
        val isCall = notif.category == Notification.CATEGORY_CALL ||
            fullText.contains("incoming voice call", ignoreCase = true) ||
            fullText.contains("incoming video call", ignoreCase = true) ||
            fullText.contains("is calling", ignoreCase = true)

        var answerIntent: PendingIntent? = null
        var declineIntent: PendingIntent? = null
        var replyIntent: PendingIntent? = null
        var replyRemoteInput: RemoteInput? = null

        notif.actions?.forEach { action ->
            val label = action.title?.toString().orEmpty().lowercase()
            if (action.remoteInputs != null && action.remoteInputs.isNotEmpty()) {
                replyIntent = action.actionIntent
                replyRemoteInput = action.remoteInputs.first()
            } else if (label.contains("answer") || label.contains("accept")) {
                answerIntent = action.actionIntent
            } else if (label.contains("decline") || label.contains("reject") || label.contains("hang up")) {
                declineIntent = action.actionIntent
            }
        }

        if (isCall) {
            app.container.callOrchestrator.onIncomingVoipCall(
                appChannel = channelName,
                callerName = title.ifBlank { "Unknown" },
                senderKey = sbn.key,
                answerIntent = answerIntent,
                declineIntent = declineIntent,
                replyActionIntent = replyIntent,
                replyRemoteInput = replyRemoteInput
            )
        } else if (title.isNotBlank() && fullText.isNotBlank()) {
            app.container.callOrchestrator.handleFollowUpChatMessage(
                senderTitle = title,
                messageText = fullText,
                replyIntent = replyIntent,
                remoteInput = replyRemoteInput
            )
        }
    }
}
