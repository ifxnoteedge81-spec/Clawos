package com.example.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Base64
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import com.example.ClawOSApplication
import com.example.privacy.PrivacyGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.random.Random

data class UiActionStep(
    val action: String,
    val target: String = "",
    val packageName: String = "",
    val text: String = "",
    val direction: String = "",
    val submit: Boolean = false
)

data class AccessibilityStatus(
    val isServiceConnected: Boolean = false,
    val pocketLockActive: Boolean = false,
    val idleBlackScreenActive: Boolean = false,
    val privacyBlinded: Boolean = false,
    val activePackage: String = "",
    val lastActionNote: String = "Accessibility idle"
)

class AgentAccessibilityService : AccessibilityService() {

    companion object {
        private val _status = MutableStateFlow(AccessibilityStatus())
        val status: StateFlow<AccessibilityStatus> = _status.asStateFlow()

        @Volatile
        var instance: AgentAccessibilityService? = null
            private set

        private val POPUP_DISMISS_LABELS = listOf(
            "skip", "close", "later", "not now", "no thanks", "dismiss", "maybe later", "skip ad"
        )
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val privacyGuard = PrivacyGuard()
    private var windowManager: WindowManager? = null
    private var pocketOverlayView: View? = null
    private var originalBrightness: Int? = null

    // Volume Up -> Volume Down -> Volume Up within 2000ms fail-safe unlock sequence
    private val volumeSequence = ArrayDeque<Pair<Int, Long>>(3)
    private var lastReportedPackage: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        _status.value = _status.value.copy(
            isServiceConnected = true,
            lastActionNote = "UI Eye & Hands connected"
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString().orEmpty()
        val root = runCatching { rootInActiveWindow }.getOrNull()

        // Quick-Settings Guard: prevent Airplane / Wi-Fi / Data toggles when armed or pocket-locked
        val app = application as? ClawOSApplication
        val qsGuard = app?.container?.vaultManager?.isQuickSettingsGuardEnabled() == true &&
            (app.container.vaultManager.isAntiTheftArmed() || _status.value.pocketLockActive)
        if (qsGuard && pkg == "com.android.systemui" && root != null) {
            val hitNodes = mutableListOf<AccessibilityNodeInfo>()
            findMatchingNodes(root, hitNodes) { node ->
                val lbl = (node.text?.toString().orEmpty() + " " + node.contentDescription?.toString().orEmpty())
                    .lowercase()
                lbl.contains("airplane") || lbl.contains("wi-fi") || lbl.contains("wifi") ||
                    lbl.contains("mobile data") || lbl.contains("internet")
            }
            if (hitNodes.isNotEmpty()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
                } else {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
                _status.value = _status.value.copy(
                    lastActionNote = "Quick-Settings Guard blocked connectivity toggle!"
                )
                return
            }
        }

        val privacy = privacyGuard.evaluateScreen(pkg, root)
        if (pkg.isNotBlank() && pkg != lastReportedPackage) {
            lastReportedPackage = pkg
            app?.container?.voiceEngine?.onForegroundAppChanged(pkg)
        }
        _status.value = _status.value.copy(
            privacyBlinded = privacy.isBlinded,
            activePackage = pkg,
            lastActionNote = if (privacy.isBlinded) privacy.reason else _status.value.lastActionNote
        )
    }

    override fun onInterrupt() {
        _status.value = _status.value.copy(lastActionNote = "Accessibility interrupted by system")
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val code = event.keyCode
            if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
                val now = System.currentTimeMillis()
                volumeSequence.addLast(code to now)
                while (volumeSequence.size > 3) volumeSequence.removeFirst()

                if (volumeSequence.size == 3) {
                    val (k1, t1) = volumeSequence[0]
                    val (k2, _) = volumeSequence[1]
                    val (k3, t3) = volumeSequence[2]
                    if (k1 == KeyEvent.KEYCODE_VOLUME_UP &&
                        k2 == KeyEvent.KEYCODE_VOLUME_DOWN &&
                        k3 == KeyEvent.KEYCODE_VOLUME_UP &&
                        (t3 - t1) <= 2000L
                    ) {
                        volumeSequence.clear()
                        if (_status.value.pocketLockActive || _status.value.idleBlackScreenActive) {
                            disablePocketLockAndIdleScreen()
                            _status.value = _status.value.copy(
                                lastActionNote = "Unlocked via hardware Volume Up -> Down -> Up combo!"
                            )
                            return true
                        }
                    }
                }
            } else if (code == KeyEvent.KEYCODE_HEADSETHOOK) {
                val app = application as? ClawOSApplication
                app?.container?.voiceEngine?.handleMediaButtonHook()
                return true
            }
        }
        return super.onKeyEvent(event)
    }

    fun enablePocketTouchLock(idleOledDim: Boolean = false) {
        if (pocketOverlayView != null) return
        val wm = windowManager ?: return

        if (idleOledDim && Settings.System.canWrite(this)) {
            runCatching {
                originalBrightness = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS)
                Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 5)
            }
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            isClickable = true
            isFocusable = true
            setOnTouchListener { _, _ -> true } // Absorb all pocket/leg touches
            val label = TextView(context).apply {
                text = if (idleOledDim) {
                    "CLAWOS IDLE OLED LOCK\nPress Vol+ → Vol- → Vol+ (2s) to unlock"
                } else {
                    "CLAWOS POCKET TOUCH-LOCK\nPress Vol+ → Vol- → Vol+ (2s) or Face Verify to unlock"
                }
                setTextColor(Color.parseColor("#3300E5FF"))
                textSize = 13f
                gravity = Gravity.CENTER
            }
            addView(label)
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_FULLSCREEN,
            PixelFormat.OPAQUE
        )

        runCatching {
            wm.addView(container, params)
            pocketOverlayView = container
            _status.value = _status.value.copy(
                pocketLockActive = true,
                idleBlackScreenActive = idleOledDim,
                lastActionNote = if (idleOledDim) "Idle OLED black screen active" else "Pocket Touch-Lock active"
            )
        }
    }

    fun disablePocketLockAndIdleScreen() {
        pocketOverlayView?.let { view ->
            runCatching { windowManager?.removeView(view) }
            pocketOverlayView = null
        }
        originalBrightness?.let { prev ->
            if (Settings.System.canWrite(this)) {
                runCatching {
                    Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, prev)
                }
            }
            originalBrightness = null
        }
        _status.value = _status.value.copy(
            pocketLockActive = false,
            idleBlackScreenActive = false,
            lastActionNote = "Pocket Touch-Lock unlocked"
        )
    }

    fun inspectCurrentUiTreeSummary(): String {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return "No active window root."
        if (privacyGuard.evaluateScreen(root.packageName?.toString(), root).isBlinded) {
            return "BLINDED by PrivacyGuard (sensitive app or password field active)."
        }
        val sb = StringBuilder()
        collectUiNodes(root, sb, depth = 0, count = intArrayOf(0))
        return sb.toString().ifBlank { "No interactive nodes found." }
    }

    private fun collectUiNodes(
        node: AccessibilityNodeInfo,
        out: StringBuilder,
        depth: Int,
        count: IntArray
    ) {
        if (depth > 12 || count[0] >= 45) return
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (node.isClickable || node.isEditable || text.isNotEmpty() || desc.isNotEmpty()) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            out.appendLine(
                "[${count[0]++}] cls=${node.className?.toString()?.substringAfterLast('.')} " +
                    "click=${node.isClickable} edit=${node.isEditable} " +
                    "text='$text' desc='$desc' bounds=${rect.toShortString()}"
            )
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectUiNodes(child, out, depth + 1, count)
        }
    }

    fun dismissPopupsHumanLike(): Int {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return 0
        if (privacyGuard.evaluateScreen(root.packageName?.toString(), root).isBlinded) return 0
        var dismissed = 0
        val matches = mutableListOf<AccessibilityNodeInfo>()
        findMatchingNodes(root, matches) { node ->
            val label = (node.text?.toString().orEmpty() + " " + node.contentDescription?.toString().orEmpty())
                .trim().lowercase()
            node.isClickable && POPUP_DISMISS_LABELS.any { label == it || label.startsWith("$it ") }
        }
        matches.take(3).forEach { target ->
            if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                dismissed++
            }
        }
        _status.value = _status.value.copy(
            lastActionNote = if (dismissed > 0) "Dismissed $dismissed popup(s)" else "No popups detected"
        )
        return dismissed
    }

    fun clickElementWithSelfHealing(
        targetLabel: String,
        routineId: String? = null,
        targetPackage: String = ""
    ) {
        serviceScope.launch {
            val root = runCatching { rootInActiveWindow }.getOrNull()
            if (root != null && privacyGuard.evaluateScreen(root.packageName?.toString(), root).isBlinded) {
                _status.value = _status.value.copy(lastActionNote = "Blocked by PrivacyGuard.")
                return@launch
            }

            // 1. Primary Zero-Screenshot UI Eye (including clickable parent container lookup)
            if (root != null) {
                val found = mutableListOf<AccessibilityNodeInfo>()
                findMatchingNodes(root, found) { node ->
                    val txt = node.text?.toString().orEmpty()
                    val desc = node.contentDescription?.toString().orEmpty()
                    txt.contains(targetLabel, ignoreCase = true) || desc.contains(targetLabel, ignoreCase = true)
                }
                val target = found.firstOrNull { findClickableAncestor(it) != null } ?: found.firstOrNull()
                if (target != null) {
                    humanDelay()
                    val clickableNode = findClickableAncestor(target) ?: target
                    val rect = Rect()
                    clickableNode.getBoundsInScreen(rect)
                    val clicked = clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) ||
                        dispatchHumanTap(rect.centerX().toFloat(), rect.centerY().toFloat())
                    _status.value = _status.value.copy(
                        lastActionNote = if (clicked) "Clicked '$targetLabel' via UI Tree" else "Click failed for '$targetLabel'"
                    )
                    return@launch
                }
            }

            // 2. Self-Healing Vision Fallback (API 30+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                captureTemporaryScreenshotAndHeal(targetLabel, routineId, targetPackage)
            } else {
                _status.value = _status.value.copy(
                    lastActionNote = "Element '$targetLabel' missing; Vision screenshot requires Android 11+."
                )
            }
        }
    }

    private fun findClickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var curr: AccessibilityNodeInfo? = node
        var hops = 0
        while (curr != null && hops <= 4) {
            if (curr.isClickable) return curr
            curr = curr.parent
            hops++
        }
        return null
    }

    fun performNavigationAction(actionKey: String): Boolean {
        val globalId = when (actionKey.trim().lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents", "recent", "overview" -> GLOBAL_ACTION_RECENTS
            "notifications", "notif" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings", "qs" -> GLOBAL_ACTION_QUICK_SETTINGS
            "lock", "lock_screen" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) GLOBAL_ACTION_LOCK_SCREEN else return false
            else -> return false
        }
        val ok = performGlobalAction(globalId)
        _status.value = _status.value.copy(
            lastActionNote = if (ok) "Global action: $actionKey" else "Global action failed: $actionKey"
        )
        return ok
    }

    fun performScroll(direction: String): Boolean {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat().coerceAtLeast(300f)
        val h = dm.heightPixels.toFloat().coerceAtLeast(500f)
        val dir = direction.trim().lowercase()

        val (startX, startY, endX, endY) = when (dir) {
            "up" -> listOf(w * 0.5f, h * 0.30f, w * 0.5f, h * 0.78f)
            "left" -> listOf(w * 0.82f, h * 0.5f, w * 0.18f, h * 0.5f)
            "right" -> listOf(w * 0.18f, h * 0.5f, w * 0.82f, h * 0.5f)
            else -> listOf(w * 0.5f, h * 0.76f, w * 0.5f, h * 0.28f) // down = scroll down
        }
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, Random.nextLong(260L, 420L))
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val ok = dispatchGesture(gesture, null, null)
        _status.value = _status.value.copy(lastActionNote = if (ok) "Scrolled $dir" else "Scroll failed")
        return ok
    }

    fun typeTextOnActiveScreen(
        text: String,
        fieldHint: String? = null,
        submitAfter: Boolean = false
    ): Boolean {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return false
        if (privacyGuard.evaluateScreen(root.packageName?.toString(), root).isBlinded) {
            _status.value = _status.value.copy(lastActionNote = "Blocked typing by PrivacyGuard.")
            return false
        }

        val editableNodes = mutableListOf<AccessibilityNodeInfo>()
        findMatchingNodes(root, editableNodes) { it.isEditable }
        if (editableNodes.isEmpty()) return false

        val targetNode = if (!fieldHint.isNullOrBlank()) {
            editableNodes.firstOrNull { node ->
                val hint = (node.hintText?.toString().orEmpty() + " " +
                    node.text?.toString().orEmpty() + " " +
                    node.contentDescription?.toString().orEmpty())
                hint.contains(fieldHint, ignoreCase = true)
            }
        } else {
            null
        } ?: editableNodes.firstOrNull { it.isFocused } ?: editableNodes.first()

        targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val typed = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (typed && submitAfter) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                targetNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            } else {
                val submitMatches = mutableListOf<AccessibilityNodeInfo>()
                findMatchingNodes(root, submitMatches) { node ->
                    val lbl = (node.text?.toString().orEmpty() + " " + node.contentDescription?.toString().orEmpty()).lowercase()
                    (node.isClickable || findClickableAncestor(node) != null) &&
                        (lbl.contains("search") || lbl.contains("send") || lbl.contains("go"))
                }
                submitMatches.firstOrNull()?.let { node ->
                    (findClickableAncestor(node) ?: node).performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
            }
        }
        _status.value = _status.value.copy(
            lastActionNote = if (typed) "Typed '$text' via Virtual Hands" else "Failed to type text"
        )
        return typed
    }

    fun typeTextHumanLike(node: AccessibilityNodeInfo, text: String) {
        serviceScope.launch {
            val current = StringBuilder()
            for (ch in text) {
                current.append(ch)
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, current.toString())
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                delay(Random.nextLong(45L, 120L))
            }
        }
    }

    fun openPlayStoreAppInstaller(appQueryOrPackage: String) {
        val clean = appQueryOrPackage.trim()
        val uri = if (clean.contains(".")) {
            Uri.parse("market://details?id=$clean")
        } else {
            Uri.parse("market://search?q=${Uri.encode(clean)}&c=apps")
        }
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { startActivity(intent) }
        _status.value = _status.value.copy(lastActionNote = "Opened Play Store for '$clean'")
    }

    fun switchSocialAccountOrPage(targetPageName: String) {
        clickElementWithSelfHealing(targetPageName, routineId = "switch_page_$targetPageName")
    }

    private fun captureTemporaryScreenshotAndHeal(
        targetLabel: String,
        routineId: String?,
        targetPackage: String
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val app = application as? ClawOSApplication ?: return
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    serviceScope.launch(Dispatchers.IO) {
                        val hwBuf = screenshot.hardwareBuffer
                        val colorSpace = screenshot.colorSpace
                        val wrapped = Bitmap.wrapHardwareBuffer(hwBuf, colorSpace)
                        val soft = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                        hwBuf.close()
                        if (soft == null) return@launch

                        val baos = ByteArrayOutputStream()
                        soft.compress(Bitmap.CompressFormat.JPEG, 70, baos)
                        val width = soft.width
                        val height = soft.height
                        soft.recycle()

                        val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                        val prompt = "Screen is ${width}x${height} pixels. Find the UI button or target labeled '$targetLabel'. " +
                            "Respond ONLY with JSON: {\"x\": <int>, \"y\": <int>} for its center coordinate."
                        val res = app.container.aiRouterManager.analyzeVisionBase64(prompt, b64, "image/jpeg")
                        res.onSuccess { reply ->
                            val jsonMatch = Regex("""\{[^}]+\}""").find(reply)?.value ?: reply
                            val coords = runCatching {
                                val obj = JSONObject(jsonMatch)
                                obj.getInt("x").toFloat() to obj.getInt("y").toFloat()
                            }.getOrNull()
                            if (coords != null) {
                                launch(Dispatchers.Main) {
                                    humanDelay()
                                    dispatchHumanTap(coords.first, coords.second)
                                    _status.value = _status.value.copy(
                                        lastActionNote = "Self-healed '$targetLabel' via Vision at (${coords.first.toInt()}, ${coords.second.toInt()})"
                                    )
                                }
                                if (!routineId.isNullOrBlank()) {
                                    app.container.memoryManager.upsertRoutine(
                                        id = routineId,
                                        name = "Self-Healed: $targetLabel",
                                        targetPackage = targetPackage,
                                        steps = listOf("Tap '$targetLabel' at (${coords.first.toInt()},${coords.second.toInt()})")
                                    )
                                }
                            }
                        }.onFailure { err ->
                            _status.value = _status.value.copy(
                                lastActionNote = "Vision fallback paused/failed: ${err.message}"
                            )
                        }
                    }
                }

                override fun onFailure(errorCode: Int) {
                    _status.value = _status.value.copy(
                        lastActionNote = "Screenshot fallback failed with code $errorCode"
                    )
                }
            }
        )
    }

    private suspend fun humanDelay() {
        delay(Random.nextLong(35L, 85L))
    }

    private fun dispatchHumanTap(x: Float, y: Float): Boolean {
        val jitterX = (x + Random.nextInt(-4, 5)).coerceAtLeast(1f)
        val jitterY = (y + Random.nextInt(-4, 5)).coerceAtLeast(1f)
        val path = Path().apply { moveTo(jitterX, jitterY) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, Random.nextLong(55L, 110L))
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    private fun findMatchingNodes(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int = 0,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ) {
        if (depth > 18 || out.size >= 40) return
        if (predicate(node)) out.add(node)
        for (i in 0 until node.childCount) {
            if (out.size >= 40) break
            val child = node.getChild(i) ?: continue
            findMatchingNodes(child, out, depth + 1, predicate)
        }
    }

    override fun onDestroy() {
        disablePocketLockAndIdleScreen()
        serviceScope.cancel()
        instance = null
        _status.value = _status.value.copy(isServiceConnected = false)
        super.onDestroy()
    }
}
