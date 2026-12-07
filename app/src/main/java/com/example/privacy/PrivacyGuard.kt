package com.example.privacy

import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class PrivacyState(
    val isBlinded: Boolean = false,
    val activePackage: String = "",
    val reason: String = ""
)

class PrivacyGuard {

    private val defaultSensitivePackages = setOf(
        "com.bKash.customerapp",
        "com.konasl.nagad",
        "com.dbbl.rocket",
        "com.sslwireless.upay",
        "com.bracbank.astha",
        "com.citybank.citytouch",
        "com.easternbank.skybanking",
        "com.dutchbanglabank.nexuspay",
        "com.android.vending.billing",
        "com.google.android.apps.walletnfcrel",
        "com.x8bit.bitwarden",
        "keepass2android.keepass2android",
        "com.lastpass.lpandroid",
        "com.onepassword.android"
    )

    private val sensitiveKeywords = listOf(
        "bkash", "nagad", "rocket", "upay", "bank", "wallet",
        "password", "passcode", "pin", "cvv", "card number", "otp"
    )

    private val _state = MutableStateFlow(PrivacyState())
    val state: StateFlow<PrivacyState> = _state.asStateFlow()

    fun evaluateScreen(packageName: String?, root: AccessibilityNodeInfo?): PrivacyState {
        val pkg = packageName.orEmpty()
        if (pkg.isNotBlank() && isSensitivePackage(pkg)) {
            val s = PrivacyState(
                isBlinded = true,
                activePackage = pkg,
                reason = "Sensitive financial/vault app active ($pkg)"
            )
            _state.value = s
            return s
        }

        if (root != null && containsPasswordOrPaymentField(root, depth = 0)) {
            val s = PrivacyState(
                isBlinded = true,
                activePackage = pkg,
                reason = "Password or payment input field detected on screen"
            )
            _state.value = s
            return s
        }

        val clear = PrivacyState(isBlinded = false, activePackage = pkg, reason = "")
        _state.value = clear
        return clear
    }

    fun isSensitivePackage(pkg: String): Boolean {
        if (defaultSensitivePackages.any { it.equals(pkg, ignoreCase = true) }) return true
        val lower = pkg.lowercase()
        return lower.contains("bkash") ||
            lower.contains("nagad") ||
            lower.contains("bank") ||
            lower.contains("wallet") ||
            lower.contains("authenticator")
    }

    private fun containsPasswordOrPaymentField(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth > 14) return false
        if (node.isPassword) return true
        val text = (node.text?.toString().orEmpty() + " " + node.contentDescription?.toString().orEmpty()).lowercase()
        if (text.isNotBlank() && sensitiveKeywords.any { kw ->
                kw in listOf("pin", "cvv", "card number", "bkash pin", "nagad pin") && text.contains(kw)
            }
        ) {
            return true
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val hit = containsPasswordOrPaymentField(child, depth + 1)
            if (hit) return true
        }
        return false
    }
}
