package com.example.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.ClawOSApplication

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val app = context.applicationContext as? ClawOSApplication
        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                AgentForegroundService.scheduleWorkManagerWatchdog(context.applicationContext)
                runCatching { AgentForegroundService.start(context.applicationContext) }
            }
            "android.intent.action.SIM_STATE_CHANGED" -> {
                app?.container?.remoteCommandService?.checkSimTampering()
            }
        }
    }
}
