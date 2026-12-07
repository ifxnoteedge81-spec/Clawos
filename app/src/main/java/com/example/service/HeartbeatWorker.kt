package com.example.service

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.ClawOSApplication

class HeartbeatWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? ClawOSApplication
        if (!AgentForegroundService.status.value.isRunning) {
            runCatching { AgentForegroundService.start(applicationContext) }
        }
        app?.container?.remoteCommandService?.checkSimTampering()
        app?.container?.remoteCommandService?.evaluateDeadManSwitch()
        app?.container?.remoteCommandService?.pollRemoteCommandRelayOnce()
        return Result.success()
    }
}
