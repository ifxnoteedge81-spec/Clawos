package com.example.ui.screens

import android.webkit.WebView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Public
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.browser.HandoverState
import com.example.browser.WebAgentState
import com.example.ui.theme.AmberSecondary
import com.example.ui.theme.CyanPrimary
import com.example.ui.theme.MonoFontFamily

@Composable
fun SmartBrowserScreen(
    webState: WebAgentState,
    onConfigureWebView: (WebView) -> Unit,
    onLoadUrl: (String) -> Unit,
    onExtractDom: () -> Unit,
    onAutofillShipping: () -> Unit,
    onInjectOtp: (String) -> Unit,
    onResumeHandover: () -> Unit
) {
    var urlInput by remember(webState.currentUrl) { mutableStateOf(webState.currentUrl) }
    var otpInput by remember(webState.latestOtpCode) { mutableStateOf(webState.latestOtpCode) }

    val presets = listOf(
        "Daraz" to "https://www.daraz.com.bd",
        "Chaldal" to "https://chaldal.com",
        "Shohoz" to "https://www.shohoz.com",
        "BD Rail" to "https://eticket.railway.gov.bd",
        "Amazon" to "https://www.amazon.com",
        "Fiverr" to "https://www.fiverr.com"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = urlInput,
                onValueChange = { urlInput = it },
                label = { Text("Smart WebView URL") },
                singleLine = true,
                modifier = Modifier
                    .weight(1f)
                    .testTag("browser_url_input")
            )
            Button(
                onClick = { onLoadUrl(urlInput) },
                modifier = Modifier.testTag("browser_go_button")
            ) {
                Icon(Icons.Default.Public, contentDescription = "Navigate")
            }
        }

        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(vertical = 2.dp)
        ) {
            items(presets) { (name, url) ->
                AssistChip(
                    onClick = {
                        urlInput = url
                        onLoadUrl(url)
                    },
                    label = { Text(name) }
                )
            }
        }

        if (webState.handoverState == HandoverState.PAUSED_FOR_HUMAN) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Default.PauseCircle, contentDescription = null, tint = AmberSecondary)
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Human Handover Active", style = MaterialTheme.typography.titleMedium, color = AmberSecondary)
                        Text(webState.handoverReason, style = MaterialTheme.typography.bodyMedium)
                    }
                    Button(
                        onClick = onResumeHandover,
                        modifier = Modifier.testTag("resume_handover_button")
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("Done")
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(onClick = onExtractDom, modifier = Modifier.weight(1f)) {
                Text("Read DOM")
            }
            OutlinedButton(onClick = onAutofillShipping, modifier = Modifier.weight(1f)) {
                Text("Fill Address")
            }
            OutlinedTextField(
                value = otpInput,
                onValueChange = { otpInput = it.filter(Char::isDigit).take(8) },
                placeholder = { Text("OTP") },
                singleLine = true,
                modifier = Modifier.width(96.dp)
            )
            OutlinedButton(onClick = { onInjectOtp(otpInput) }) {
                Text("Fill OTP")
            }
        }

        if (webState.extractedDomSummary.isNotBlank()) {
            Text(
                text = webState.extractedDomSummary.take(260),
                fontFamily = MonoFontFamily,
                style = MaterialTheme.typography.labelSmall,
                color = CyanPrimary
            )
        }

        AndroidView(
            factory = { ctx ->
                WebView(ctx).apply {
                    onConfigureWebView(this)
                    loadUrl(webState.currentUrl)
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        )
    }
}
