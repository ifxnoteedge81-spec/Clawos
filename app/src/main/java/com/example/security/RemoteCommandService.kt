package com.example.security

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.example.accessibility.AgentAccessibilityService
import com.example.core.VaultManager
import com.example.memory.MemoryManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

data class AntiTheftState(
    val isArmed: Boolean = false,
    val isDeviceAdminActive: Boolean = false,
    val quickSettingsGuardEnabled: Boolean = false,
    val simBaselineSnapshot: String = "",
    val simTamperAlert: Boolean = false,
    val deadManTriggered: Boolean = false,
    val lastRemoteCommandStatus: String = "No remote commands received"
)

class RemoteCommandService(
    private val context: Context,
    private val vaultManager: VaultManager,
    private val memoryManager: MemoryManager,
    private val deviceAdminController: DeviceAdminController
) {

    private val okHttp = OkHttpClient()

    private val _state = MutableStateFlow(
        AntiTheftState(
            isArmed = vaultManager.isAntiTheftArmed(),
            isDeviceAdminActive = deviceAdminController.isAdminActive(),
            quickSettingsGuardEnabled = vaultManager.isQuickSettingsGuardEnabled(),
            simBaselineSnapshot = vaultManager.getBaselineSimSnapshot()
        )
    )
    val state: StateFlow<AntiTheftState> = _state.asStateFlow()

    fun refreshState() {
        _state.value = _state.value.copy(
            isArmed = vaultManager.isAntiTheftArmed(),
            isDeviceAdminActive = deviceAdminController.isAdminActive(),
            quickSettingsGuardEnabled = vaultManager.isQuickSettingsGuardEnabled(),
            simBaselineSnapshot = vaultManager.getBaselineSimSnapshot()
        )
    }

    fun setArmed(armed: Boolean) {
        vaultManager.setAntiTheftArmed(armed)
        if (armed && vaultManager.getBaselineSimSnapshot().isBlank()) {
            captureSimBaseline()
        }
        vaultManager.recordOwnerCheckIn()
        refreshState()
    }

    fun setQuickSettingsGuard(enabled: Boolean) {
        vaultManager.setQuickSettingsGuardEnabled(enabled)
        refreshState()
    }

    fun captureSimBaseline(): String {
        val snap = readCurrentSimSignature()
        vaultManager.saveBaselineSimSnapshot(snap)
        _state.value = _state.value.copy(
            simBaselineSnapshot = snap,
            simTamperAlert = false,
            lastRemoteCommandStatus = "Saved SIM baseline: $snap"
        )
        return snap
    }

    fun checkSimTampering(): Boolean {
        if (!vaultManager.isAntiTheftArmed()) return false
        val baseline = vaultManager.getBaselineSimSnapshot()
        if (baseline.isBlank()) return false
        val current = readCurrentSimSignature()
        val tampered = current != baseline || current.contains("ABSENT")
        _state.value = _state.value.copy(simTamperAlert = tampered)
        if (tampered) {
            deviceAdminController.lockDeviceNow()
            _state.value = _state.value.copy(
                lastRemoteCommandStatus = "SIM-CHANGE/REMOVAL DETECTED ($current != $baseline) — Device Locked!"
            )
        }
        return tampered
    }

    fun evaluateDeadManSwitch(): Boolean {
        if (!vaultManager.isAntiTheftArmed()) return false
        val lastCheckIn = vaultManager.getLastOwnerCheckInMillis()
        val limitMs = vaultManager.getDeadManHours() * 3_600_000L
        val expired = (System.currentTimeMillis() - lastCheckIn) > limitMs
        _state.value = _state.value.copy(deadManTriggered = expired)
        if (expired) {
            deviceAdminController.lockDeviceNow()
            _state.value = _state.value.copy(
                lastRemoteCommandStatus = "Dead-Man's Switch expired (${vaultManager.getDeadManHours()}h) — Device Locked!"
            )
        }
        return expired
    }

    fun recordOwnerCheckIn() {
        vaultManager.recordOwnerCheckIn()
        _state.value = _state.value.copy(
            deadManTriggered = false,
            lastRemoteCommandStatus = "Owner check-in recorded (Dead-Man timer reset)."
        )
    }

    /**
     * Generates a signed JSON command payload for the paired secondary device
     * using HMAC-SHA256(secret, "$command:$timestampSec").
     */
    fun createSignedCommandJson(command: String): String {
        val ts = System.currentTimeMillis() / 1000L
        val sig = computeHmacSha256(vaultManager.getOrCreateHmacSecret(), "$command:$ts")
        return JSONObject().apply {
            put("cmd", command)
            put("ts", ts)
            put("sig", sig)
        }.toString()
    }

    /**
     * Verifies HMAC-SHA256 signature & 5-minute replay window before executing
     * LOCK / WIPE / UNLOCK_POCKET / PING commands.
     */
    suspend fun verifyAndExecuteSignedCommand(jsonPayload: String): Result<String> = runCatching {
        val obj = JSONObject(jsonPayload)
        val cmd = obj.getString("cmd").uppercase()
        val ts = obj.getLong("ts")
        val sig = obj.getString("sig")

        val nowSec = System.currentTimeMillis() / 1000L
        require(abs(nowSec - ts) <= 300L) { "Command timestamp expired (>5 min)." }

        val expected = computeHmacSha256(vaultManager.getOrCreateHmacSecret(), "$cmd:$ts")
        require(constantTimeEquals(expected, sig)) { "Invalid HMAC-SHA256 signature." }

        val outcome = when (cmd) {
            "LOCK" -> {
                val ok = deviceAdminController.lockDeviceNow()
                if (ok) "Remote LOCK executed." else "Device Admin not active; cannot lock."
            }
            "WIPE" -> {
                val ok = deviceAdminController.emergencyWipeDevice()
                if (ok) "Remote WIPE triggered." else "Device Admin not active; cannot wipe."
            }
            "UNLOCK_POCKET" -> {
                AgentAccessibilityService.instance?.disablePocketLockAndIdleScreen()
                "Pocket Touch-Lock unlocked by paired secondary device."
            }
            "PING" -> {
                "ClawOS online & armed=${vaultManager.isAntiTheftArmed()}"
            }
            else -> error("Unknown command: $cmd")
        }

        memoryManager.logActivity("AntiTheft", cmd, outcome)
        _state.value = _state.value.copy(lastRemoteCommandStatus = outcome)
        outcome
    }

    suspend fun pollRemoteCommandRelayOnce(): String? = withContext(Dispatchers.IO) {
        val relayUrl = vaultManager.getRemoteRelayUrl()
        if (relayUrl.isBlank()) return@withContext null
        val req = Request.Builder().url(relayUrl).build()
        val bodyText = runCatching {
            okHttp.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string()
            }
        }.getOrNull() ?: return@withContext null

        if (bodyText.trim().startsWith("{")) {
            return@withContext verifyAndExecuteSignedCommand(bodyText).getOrNull()
        }
        null
    }

    private fun readCurrentSimSignature(): String {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            ?: return "NO_TELEPHONY"
        val simState = when (tm.simState) {
            TelephonyManager.SIM_STATE_ABSENT -> "ABSENT"
            TelephonyManager.SIM_STATE_READY -> "READY"
            else -> "STATE_${tm.simState}"
        }
        val op = tm.simOperatorName.orEmpty().ifBlank { "UNKNOWN_OP" }
        val hasPhoneState = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        val subIds = if (hasPhoneState && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
            val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            @Suppress("MissingPermission")
            sm?.activeSubscriptionInfoList?.joinToString(",") { "${it.subscriptionId}:${it.carrierName}" } ?: "NO_SUBS"
        } else {
            "NO_PERM"
        }
        return "$simState|$op|$subIds"
    }

    private fun computeHmacSha256(secret: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
        return diff == 0
    }
}
