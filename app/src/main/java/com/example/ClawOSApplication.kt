package com.example

import android.app.Application
import com.example.ai.AIRouterManager
import com.example.ai.LocalLlmEngine
import com.example.ai.ensureFirebaseInitialized
import com.example.browser.StealthWebViewManager
import com.example.comms.CallOrchestrator
import com.example.core.CrashCatcher
import com.example.core.LaneQueue
import com.example.core.VaultManager
import com.example.data.AgentDatabase
import com.example.memory.MemoryManager
import com.example.memory.OwnerIdentityEngine
import com.example.ota.UpdateManager
import com.example.security.DeviceAdminController
import com.example.security.RemoteCommandService
import com.example.sensors.SensorHealthManager
import com.example.skills.SkillManager
import com.example.vision.CameraVisionManager
import com.example.voice.VoiceEngine

class AppContainer(application: Application) {
    val crashCatcher = CrashCatcher(application).apply { install() }
    val vaultManager = VaultManager(application)
    val laneQueue = LaneQueue()
    val database = AgentDatabase.getInstance(application)
    val memoryManager = MemoryManager(
        context = application,
        laneQueue = laneQueue,
        memoryDao = database.memoryEntryDao(),
        transcriptDao = database.transcriptDao(),
        activityLogDao = database.activityLogDao(),
        routineDao = database.routineDao()
    )
    val skillManager = SkillManager(application)
    val sensorHealthManager = SensorHealthManager(application)
    val localLlmEngine = LocalLlmEngine(
        context = application,
        vaultManager = vaultManager
    ).apply {
        preloadSavedModelIfPresent()
    }
    val aiRouterManager = AIRouterManager(
        context = application,
        laneQueue = laneQueue,
        vaultManager = vaultManager,
        memoryManager = memoryManager,
        skillManager = skillManager,
        sensorHealthManager = sensorHealthManager,
        localLlmEngine = localLlmEngine
    )
    val ownerIdentityEngine = OwnerIdentityEngine(
        context = application,
        vaultManager = vaultManager,
        memoryManager = memoryManager,
        aiRouterManager = aiRouterManager
    ).also { identityEngine ->
        aiRouterManager.onScanDeviceIntoMemory = {
            identityEngine.scanDeviceIntoMemory().getOrElse { "Scan error: ${it.message}" }
        }
    }
    val updateManager = UpdateManager(application, vaultManager)

    // Phase 2 Organs
    val voiceEngine = VoiceEngine(
        context = application,
        vaultManager = vaultManager,
        memoryManager = memoryManager,
        aiRouterManager = aiRouterManager
    )
    val cameraVisionManager = CameraVisionManager(
        context = application,
        vaultManager = vaultManager,
        memoryManager = memoryManager,
        sensorHealthManager = sensorHealthManager,
        aiRouterManager = aiRouterManager
    )
    val stealthWebViewManager = StealthWebViewManager(
        context = application,
        vaultManager = vaultManager,
        onWebViewMicStateChanged = { active -> voiceEngine.setExternalWebViewMicActive(active) }
    )

    // Phase 3 Comms & Anti-Theft Guard
    val callOrchestrator = CallOrchestrator(
        context = application,
        vaultManager = vaultManager,
        memoryManager = memoryManager,
        voiceEngine = voiceEngine,
        aiRouterManager = aiRouterManager
    )
    val deviceAdminController = DeviceAdminController(application)
    val remoteCommandService = RemoteCommandService(
        context = application,
        vaultManager = vaultManager,
        memoryManager = memoryManager,
        deviceAdminController = deviceAdminController
    )
}

class ClawOSApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        ensureFirebaseInitialized(this)
        container = AppContainer(this)
    }
}
