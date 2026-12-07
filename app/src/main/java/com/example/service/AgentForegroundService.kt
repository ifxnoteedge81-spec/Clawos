package com.example.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.example.ClawOSApplication
import com.example.MainActivity
import com.example.R
import com.example.accessibility.AgentAccessibilityService
import com.example.comms.ClawNotificationListenerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

data class HeartbeatStatus(
    val isRunning: Boolean = false,
    val lastHeartbeatTime: String = "Not started",
    val lastBriefingSummary: String = "No briefing generated yet",
    val xosPermissionHealthAlert: String? = null
)

class AgentForegroundService : Service() {

    companion object {
        const val CHANNEL_HEARTBEAT = "clawos_heartbeat_channel"
        const val CHANNEL_ALERTS = "clawos_alerts_channel"
        const val NOTIF_ID_HEARTBEAT = 1001
        const val NOTIF_ID_ALERT = 1002
        const val ACTION_START = "com.example.action.START_HEARTBEAT"
        const val ACTION_STOP = "com.example.action.STOP_HEARTBEAT"
        const val ACTION_RUN_BRIEFING = "com.example.action.RUN_BRIEFING"

        private val _status = MutableStateFlow(HeartbeatStatus())
        val status: StateFlow<HeartbeatStatus> = _status.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, AgentForegroundService::class.java).setAction(ACTION_START)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, AgentForegroundService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }

        fun scheduleWorkManagerWatchdog(context: Context) {
            val req = PeriodicWorkRequestBuilder<HeartbeatWorker>(15, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "clawos_xos_watchdog",
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var heartbeatJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ClawOS::HeartbeatWakeLock").apply {
            setReferenceCounted(false)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RUN_BRIEFING -> {
                promoteToForeground()
                scope.launch { runBriefingCycle(speakOut = true) }
                return START_STICKY
            }
            else -> {
                promoteToForeground()
                scheduleWorkManagerWatchdog(applicationContext)
                startHeartbeatLoop()
                return START_STICKY
            }
        }
    }

    private fun promoteToForeground() {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val app = application as? ClawOSApplication
        val hasMicPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val wakeEnabled = app?.container?.vaultManager?.isHandsFreeWakeEnabled() == true

        val notification = NotificationCompat.Builder(this, CHANNEL_HEARTBEAT)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("ClawOS 24/7 Heartbeat & Voice Active")
            .setContentText(
                if (hasMicPermission && wakeEnabled) {
                    "Listening for wake call (Phone Mic / BT), sensors & guard."
                } else {
                    "Monitoring sensors, XOS permissions, calls & remote guard."
                }
            )
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val fgsType = if (hasMicPermission && wakeEnabled) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            startForeground(NOTIF_ID_HEARTBEAT, notification, fgsType)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID_HEARTBEAT,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIF_ID_HEARTBEAT, notification)
        }

        if (hasMicPermission && wakeEnabled) {
            app?.container?.voiceEngine?.ensureWakeMonitorIfReady()
        }

        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire(60 * 60 * 1000L) // 1h renewable partial wake lock
        }
        _status.value = _status.value.copy(isRunning = true)
    }

    private fun startHeartbeatLoop() {
        if (heartbeatJob?.isActive == true) return
        val app = application as? ClawOSApplication ?: return
        app.container.sensorHealthManager.startMonitoring()

        heartbeatJob = scope.launch {
            while (isActive) {
                runBriefingCycle(speakOut = false)
                app.container.remoteCommandService.checkSimTampering()
                app.container.remoteCommandService.evaluateDeadManSwitch()
                app.container.remoteCommandService.pollRemoteCommandRelayOnce()
                delay(5 * 60_000L)
            }
        }
    }

    private suspend fun runBriefingCycle(speakOut: Boolean) {
        val app = application as? ClawOSApplication ?: return
        app.container.sensorHealthManager.refreshSystemSnapshot()
        val health = app.container.sensorHealthManager.health.value
        val xosAlert = checkXosPermissionHealth()
        val nowStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

        val summary = buildString {
            append("Daily Heartbeat ($nowStr): ")
            append("Battery ${health.batteryPercent}% (${health.batteryTempC}°C)")
            if (health.isThermalWarning) append(" [THERMAL >42C]")
            if (health.pauseHeavyMediaTasks) append(" [LOW BATTERY PAUSE]")
            append(" | RAM ${health.ramUsedMb}/${health.ramTotalMb}MB")
            append(" | Armed=${app.container.vaultManager.isAntiTheftArmed()}")
            if (xosAlert != null) append(" | XOS Alert: $xosAlert")
        }

        _status.value = _status.value.copy(
            isRunning = true,
            lastHeartbeatTime = nowStr,
            lastBriefingSummary = summary,
            xosPermissionHealthAlert = xosAlert
        )
        app.container.memoryManager.logActivity("Heartbeat", "Cycle", summary)

        if (xosAlert != null) {
            postAlertNotification("XOS Permission Watchdog Alert", xosAlert)
        }
        if (speakOut) {
            app.container.voiceEngine.speak(summary)
        }
    }

    private fun checkXosPermissionHealth(): String? {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batteryExempt = pm?.isIgnoringBatteryOptimizations(packageName) ?: true
        val accActive = AgentAccessibilityService.status.value.isServiceConnected
        val notifListenerActive = ClawNotificationListenerService.isConnected.value

        val missing = mutableListOf<String>()
        if (!batteryExempt) missing.add("Battery Exemption")
        if (!accActive) missing.add("Accessibility Service")
        if (!notifListenerActive) missing.add("Notification Listener")
        return if (missing.isEmpty()) null else "XOS disabled: ${missing.joinToString(", ")}"
    }

    private fun postAlertNotification(title: String, message: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notif = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(message)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIF_ID_ALERT, notif)
    }

    private fun createChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_HEARTBEAT,
                "ClawOS 24/7 Heartbeat",
                NotificationManager.IMPORTANCE_LOW
            )
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ALERTS,
                "ClawOS Guard & XOS Alerts",
                NotificationManager.IMPORTANCE_HIGH
            )
        )
    }

    override fun onDestroy() {
        heartbeatJob?.cancel()
        if (wakeLock?.isHeld == true) {
            runCatching { wakeLock?.release() }
        }
        _status.value = _status.value.copy(isRunning = false)
        scope.cancel()
        super.onDestroy()
    }
}
