package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PhonelinkSetup
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.sensors.DeviceHealthSnapshot
import com.example.ui.PermissionChecklistItem
import com.example.ui.SpecialPermissionType
import com.example.ui.theme.AmberSecondary
import com.example.ui.theme.CrimsonError
import com.example.ui.theme.CyanPrimary
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.MonoFontFamily

@Composable
fun OnboardingHealthScreen(
    checklist: List<PermissionChecklistItem>,
    health: DeviceHealthSnapshot,
    restrictedGuideAck: Boolean,
    xosGuideAck: Boolean,
    onRequestRuntimePermission: (String) -> Unit,
    onLaunchSpecialPermission: (SpecialPermissionType) -> Unit,
    onToggleRestrictedAck: (Boolean) -> Unit,
    onToggleXosAck: (Boolean) -> Unit,
    onRefreshHealth: () -> Unit
) {
    val context = LocalContext.current

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "Hardware & Sensor Health",
                        style = MaterialTheme.typography.headlineMedium,
                        color = CyanPrimary
                    )
                    Text(
                        text = health.formattedLocalTime.ifBlank { "Live Telemetry" },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedButton(
                    onClick = onRefreshHealth,
                    modifier = Modifier.testTag("refresh_health_button")
                ) {
                    Text("Refresh")
                }
            }
        }

        if (health.pauseHeavyMediaTasks || health.isThermalWarning) {
            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(Icons.Default.BatteryAlert, contentDescription = "Power guard", tint = CrimsonError)
                        Column {
                            Text(
                                text = if (health.pauseHeavyMediaTasks) {
                                    "Low Battery Guard Active (<15%)"
                                } else {
                                    "Thermal Guard Active (>42°C)"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                color = CrimsonError
                            )
                            Text(
                                text = "Heavy CameraX & Media3 tasks are paused automatically until charging or cooled down.",
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "LIVE SENSORS & TELEMETRY",
                        style = MaterialTheme.typography.labelSmall,
                        color = CyanPrimary
                    )
                    SensorRow(
                        icon = Icons.Default.Sensors,
                        label = "Proximity (Auto-Pocket-Lock)",
                        value = if (!health.hasProximitySensor) "Sensor N/A"
                        else "${health.proximityCm} cm (${if (health.isNearPocket) "NEAR" else "CLEAR"})"
                    )
                    SensorRow(
                        icon = Icons.Default.Warning,
                        label = "Motion Theft Guard (Accel / Gyro)",
                        value = "${String.format("%.2f", health.accelerationG)}G | ${String.format("%.2f", health.gyroRadPerSec)} rad/s" +
                            if (health.motionTheftAlert) " [MOTION ALERT]" else ""
                    )
                    SensorRow(
                        icon = Icons.Default.LightMode,
                        label = "Ambient Light (OLED Idle Dim)",
                        value = if (health.hasLightSensor) "${health.ambientLightLux} lx" else "Sensor N/A"
                    )
                    SensorRow(
                        icon = Icons.Default.Explore,
                        label = "Compass Heading",
                        value = if (health.hasMagnetometer) "${health.compassAzimuthDeg}° ${health.compassCardinal}" else "N/A"
                    )
                    SensorRow(
                        icon = Icons.Default.Memory,
                        label = "RAM / Storage",
                        value = "${health.ramUsedMb}/${health.ramTotalMb} MB | ${String.format("%.1f", health.storageFreeGb)}/${String.format("%.1f", health.storageTotalGb)} GB free"
                    )
                    SensorRow(
                        icon = Icons.Default.PhonelinkSetup,
                        label = "Display & Battery",
                        value = "${health.displayResolution} @ ${health.displayRefreshHz}Hz | Bri ${health.displayBrightness} | ${health.batteryPercent}% (${health.batteryTempC}°C)"
                    )
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Default.Security, contentDescription = null, tint = AmberSecondary)
                        Text(
                            text = "Android 13+ Sideloaded Restricted Settings Guide",
                            style = MaterialTheme.typography.titleMedium,
                            color = AmberSecondary
                        )
                    }
                    Text(
                        text = "For sideloaded APKs on Android ${Build.VERSION.RELEASE}, Accessibility & Notification Listener are locked until unlocked in App Info:\n" +
                            "1. Tap 'Open App Info' below.\n" +
                            "2. Tap the 3-dot menu (top-right) -> 'Allow restricted settings'.\n" +
                            "3. Confirm with your fingerprint/PIN.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = restrictedGuideAck,
                                onCheckedChange = onToggleRestrictedAck
                            )
                            Text("Done", style = MaterialTheme.typography.labelLarge)
                        }
                        Button(
                            onClick = {
                                val intent = Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.parse("package:${context.packageName}")
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                context.startActivity(intent)
                            },
                            modifier = Modifier.testTag("open_app_info_button")
                        ) {
                            Text("Open App Info")
                        }
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Infinix XOS Power Marathon Survival Guide",
                        style = MaterialTheme.typography.titleMedium,
                        color = CyanPrimary
                    )
                    Text(
                        text = "• Phone Master / Settings -> Battery -> Power Marathon -> App Power Consumption -> ClawOS -> 'Don't optimize'.\n" +
                            "• Auto-Start Management -> Enable ClawOS.\n" +
                            "• Recent Apps -> Pull down / Lock ClawOS card so XOS memory cleaner never kills it.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = xosGuideAck,
                            onCheckedChange = onToggleXosAck
                        )
                        Text("Infinix XOS exemptions configured", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }

        item {
            val grantedCount = checklist.count { it.isGranted }
            Text(
                text = "Onboarding Permissions ($grantedCount/${checklist.size} Ready)",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        items(checklist, key = { it.id }) { item ->
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = if (item.isGranted) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                        contentDescription = if (item.isGranted) "Granted" else "Pending",
                        tint = if (item.isGranted) EmeraldSuccess else AmberSecondary,
                        modifier = Modifier.size(26.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(item.title, style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = item.subtitle,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (!item.isGranted) {
                        OutlinedButton(
                            onClick = {
                                when {
                                    item.runtimePermission != null -> onRequestRuntimePermission(item.runtimePermission)
                                    item.specialIntentType != null -> onLaunchSpecialPermission(item.specialIntentType)
                                }
                            },
                            modifier = Modifier.testTag("grant_${item.id}")
                        ) {
                            Text("Grant")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SensorRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    value: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = CyanPrimary, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, fontFamily = MonoFontFamily, style = MaterialTheme.typography.labelLarge)
        }
    }
}
