package com.example.browser

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.ContextCompat
import com.example.core.VaultManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class HandoverState {
    ACTIVE_AUTOPILOT,
    PAUSED_FOR_HUMAN,
    RESUMED
}

data class WebAgentState(
    val currentUrl: String = "https://www.daraz.com.bd",
    val pageTitle: String = "Smart Browser Ready",
    val handoverState: HandoverState = HandoverState.ACTIVE_AUTOPILOT,
    val handoverReason: String = "",
    val latestOtpCode: String = "",
    val extractedDomSummary: String = ""
)

class StealthWebViewManager(
    private val context: Context,
    private val vaultManager: VaultManager,
    private val onWebViewMicStateChanged: ((Boolean) -> Unit)? = null
) {

    private val _state = MutableStateFlow(WebAgentState())
    val state: StateFlow<WebAgentState> = _state.asStateFlow()

    private var activeWebView: WebView? = null

    private val sensitiveTriggers = listOf(
        "captcha", "recaptcha", "hcaptcha", "turnstile",
        "bkash", "nagad", "rocket", "sslcommerz", "checkout/payment",
        "kyc", "selfie", "card-number", "cvv", "verify-identity"
    )

    @SuppressLint("SetJavaScriptEnabled")
    fun configureWebView(webView: WebView) {
        activeWebView = webView
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
        }
        webView.addJavascriptInterface(ClawDomBridge(), "ClawDomBridge")
        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                val req = request ?: return
                val wantsAudio = req.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                if (wantsAudio && ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                ) {
                    onWebViewMicStateChanged?.invoke(true)
                    req.grant(req.resources)
                } else {
                    req.deny()
                }
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString().orEmpty()
                onWebViewMicStateChanged?.invoke(false)
                checkUrlForHumanHandover(url)
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                val safeUrl = url.orEmpty()
                _state.value = _state.value.copy(
                    currentUrl = safeUrl,
                    pageTitle = view?.title ?: safeUrl
                )
                checkUrlForHumanHandover(safeUrl)
                inspectDomForCaptchaOrPayment(view)
                CookieManager.getInstance().flush()
            }
        }
    }

    fun loadUrl(url: String) {
        onWebViewMicStateChanged?.invoke(false)
        val clean = if (url.startsWith("http://") || url.startsWith("https://")) url else "https://$url"
        _state.value = _state.value.copy(
            currentUrl = clean,
            handoverState = HandoverState.ACTIVE_AUTOPILOT,
            handoverReason = ""
        )
        activeWebView?.loadUrl(clean)
    }

    fun extractDomSnapshot() {
        val js = """
            (function() {
                var title = document.title || '';
                var inputs = Array.from(document.querySelectorAll('input,textarea,select')).slice(0, 15).map(function(el) {
                    return (el.name || el.id || el.placeholder || el.type) + '[' + el.type + ']';
                }).join(', ');
                var buttons = Array.from(document.querySelectorAll('button,a[role="button"],input[type="submit"]')).slice(0, 12).map(function(b) {
                    return (b.innerText || b.value || '').trim();
                }).filter(Boolean).join(' | ');
                var bodySnippet = (document.body ? document.body.innerText : '').replace(/\s+/g, ' ').slice(0, 400);
                ClawDomBridge.onDomSnapshot(title + '\nInputs: ' + inputs + '\nButtons: ' + buttons + '\nText: ' + bodySnippet);
            })();
        """.trimIndent()
        activeWebView?.evaluateJavascript(js, null)
    }

    fun autofillShippingFromVault() {
        val profile = vaultManager.profile.value
        val safeAddr = profile.shippingAddress.replace("'", "\\'")
        val safePhone = profile.phoneNumber.replace("'", "\\'")
        val safeName = profile.ownerName.replace("'", "\\'")
        val js = """
            (function() {
                var filled = 0;
                document.querySelectorAll('input,textarea').forEach(function(el) {
                    var hint = ((el.name || '') + ' ' + (el.id || '') + ' ' + (el.placeholder || '')).toLowerCase();
                    if (hint.includes('address') || hint.includes('street')) {
                        if ('$safeAddr') { el.value = '$safeAddr'; el.dispatchEvent(new Event('input', {bubbles:true})); filled++; }
                    } else if (hint.includes('phone') || hint.includes('mobile')) {
                        if ('$safePhone') { el.value = '$safePhone'; el.dispatchEvent(new Event('input', {bubbles:true})); filled++; }
                    } else if (hint.includes('name') && !hint.includes('user')) {
                        if ('$safeName') { el.value = '$safeName'; el.dispatchEvent(new Event('input', {bubbles:true})); filled++; }
                    }
                });
                ClawDomBridge.onDomSnapshot('Autofilled ' + filled + ' shipping/profile fields from VaultManager.');
            })();
        """.trimIndent()
        activeWebView?.evaluateJavascript(js, null)
    }

    fun onIncomingOtpReceived(otpCode: String) {
        val clean = otpCode.filter(Char::isDigit).take(8)
        if (clean.isEmpty()) return
        _state.value = _state.value.copy(latestOtpCode = clean)
        val js = """
            (function() {
                var filled = 0;
                document.querySelectorAll('input').forEach(function(el) {
                    var hint = ((el.name || '') + ' ' + (el.id || '') + ' ' + (el.placeholder || '') + ' ' + (el.autocomplete || '')).toLowerCase();
                    if (hint.includes('otp') || hint.includes('code') || hint.includes('verify') || hint.includes('pin')) {
                        el.value = '$clean';
                        el.dispatchEvent(new Event('input', {bubbles:true}));
                        filled++;
                    }
                });
                if (filled > 0) {
                    ClawDomBridge.onDomSnapshot('Auto-filled OTP $clean into ' + filled + ' field(s).');
                }
            })();
        """.trimIndent()
        activeWebView?.evaluateJavascript(js, null)
    }

    fun resumeAfterHumanHandover() {
        _state.value = _state.value.copy(
            handoverState = HandoverState.RESUMED,
            handoverReason = "Owner confirmed ('Done / হয়েছে'). Resuming browser workflow."
        )
        extractDomSnapshot()
    }

    private fun checkUrlForHumanHandover(url: String) {
        val lower = url.lowercase()
        val hit = sensitiveTriggers.firstOrNull { lower.contains(it) }
        if (hit != null) {
            _state.value = _state.value.copy(
                handoverState = HandoverState.PAUSED_FOR_HUMAN,
                handoverReason = "Paused for owner handover ($hit detected in URL). Complete manually and tap Resume or say 'Done'."
            )
        }
    }

    private fun inspectDomForCaptchaOrPayment(webView: WebView?) {
        val js = """
            (function() {
                var text = (document.body ? document.body.innerText : '').toLowerCase();
                var hasCaptcha = !!document.querySelector('iframe[src*="captcha"],iframe[src*="turnstile"],.g-recaptcha,.h-captcha');
                var hasPay = text.includes('bkash') || text.includes('nagad') || text.includes('cvv') || text.includes('verify you are human') || text.includes('kyc');
                if (hasCaptcha || hasPay) {
                    ClawDomBridge.onHandoverRequired(hasCaptcha ? 'CAPTCHA challenge detected' : 'Payment / KYC screen detected');
                }
            })();
        """.trimIndent()
        webView?.evaluateJavascript(js, null)
    }

    inner class ClawDomBridge {
        @JavascriptInterface
        fun onDomSnapshot(summary: String) {
            _state.value = _state.value.copy(extractedDomSummary = summary)
        }

        @JavascriptInterface
        fun onHandoverRequired(reason: String) {
            _state.value = _state.value.copy(
                handoverState = HandoverState.PAUSED_FOR_HUMAN,
                handoverReason = "Paused for owner handover: $reason. Say 'Done / হয়েছে' or tap Resume when finished."
            )
        }
    }
}
