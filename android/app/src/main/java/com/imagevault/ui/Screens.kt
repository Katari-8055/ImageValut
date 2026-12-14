package com.imagevault.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.imagevault.compress.QualityMetric
import com.imagevault.media.Permissions
import java.text.DateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ImageVaultApp(vm: MainViewModel) {
    val ui by vm.ui.collectAsState()
    if (!ui.consented) SetupScreen(vm, ui) else StatusScreen(vm, ui)
}

// ------------------------------------------------------------------ screen 1: setup / consent

@Composable
fun SetupScreen(vm: MainViewModel, ui: UiState) {
    val context = LocalContext.current
    var denied by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (Permissions.hasMediaAccess(context)) {
            denied = false
            vm.agreeAndStart()
        } else {
            denied = true
            vm.refresh()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("ImageVault", style = MaterialTheme.typography.headlineLarge)
        Text(
            "ImageVault backs up your photos automatically, in the background, with as little storage and data as possible.",
            style = MaterialTheme.typography.bodyLarge,
        )

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("What happens when you tap Agree", style = MaterialTheme.typography.titleMedium)
                Text("1. Scanned: the app reads the list of photos on this device (all photos you allow access to), and again whenever a new photo appears.")
                Text("2. Compressed: each photo is resized to at most 2048 px on its long edge and re-encoded (WebP, JPEG as fallback) at the lowest quality that still looks the same. Screenshots and files under 150 KB are skipped.")
                Text("3. Uploaded: the smaller copy is uploaded to the cloud storage behind this app's server (Backblaze B2). Identical photos are uploaded once.")
                Text("Your original photos are never modified or deleted.")
            }
        }

        Text(
            "You will be asked for permission to read your photos (and, on Android 13+, to show a silent status notification while a backup is running). " +
                "You can pause the backup or revoke access at any time from the status screen.",
            style = MaterialTheme.typography.bodyMedium,
        )

        if (denied) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Photo access is needed to back up your photos. Nothing was started.")
                    OutlinedButton(onClick = { openAppSettings(context) }) { Text("Open app settings") }
                }
            }
        }

        Button(
            onClick = { launcher.launch(Permissions.requestList()) },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Agree and start") }
    }
}

// ------------------------------------------------------------------ screen 2: status

@Composable
fun StatusScreen(vm: MainViewModel, ui: UiState) {
    val context = LocalContext.current
    val stats by vm.stats.collectAsState()
    val working by vm.working.collectAsState()
    var showRevoke by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        vm.refresh()
    }

    val percentSaved =
        if (stats.originalBytes > 0) (1.0 - stats.compressedBytes.toDouble() / stats.originalBytes) * 100.0 else 0.0

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("ImageVault", style = MaterialTheme.typography.headlineLarge)

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (working && !ui.paused) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            Text(
                when {
                    ui.paused -> "Paused"
                    !ui.hasAccess -> "Waiting for photo access"
                    working -> "Backing up…"
                    else -> "Idle – watching for new photos"
                },
                style = MaterialTheme.typography.titleMedium,
            )
        }

        if (ui.busy) Text("Revoking access…", color = MaterialTheme.colorScheme.primary)

        ui.message?.let { message ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(message)
                    TextButton(onClick = { vm.dismissMessage() }) { Text("Dismiss") }
                }
            }
        }

        if (!ui.hasAccess) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Photo access was revoked. Backups are stopped until you grant it again.")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { permissionLauncher.launch(Permissions.requestList()) }) { Text("Grant access") }
                        OutlinedButton(onClick = { openAppSettings(context) }) { Text("App settings") }
                    }
                }
            }
        } else if (ui.partialAccess) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Only the photos you selected are visible to ImageVault. Allow access to all photos to back up everything.")
                    OutlinedButton(onClick = { openAppSettings(context) }) { Text("Allow all photos") }
                }
            }
        }

        Card {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                StatRow("Images found", stats.total.toString())
                StatRow("Compressed", stats.compressed.toString())
                StatRow("Uploaded", stats.uploaded.toString())
                StatRow("Pending", stats.pending.toString())
                StatRow("Failed", stats.failed.toString())
                StatRow("Skipped (screenshots, small, other)", stats.skipped.toString())
                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                StatRow("Original size", formatBytes(stats.originalBytes))
                StatRow("Compressed size", formatBytes(stats.compressedBytes))
                StatRow("Saved", String.format(Locale.US, "%.1f%%", percentSaved))
                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                StatRow(
                    "Last backup",
                    if (stats.lastUpload > 0) DateFormat.getDateTimeInstance().format(Date(stats.lastUpload)) else "never",
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (ui.paused) {
                Button(onClick = { vm.resume() }, enabled = !ui.busy) { Text("Resume") }
            } else {
                Button(onClick = { vm.pause() }, enabled = !ui.busy) { Text("Pause") }
            }
            OutlinedButton(onClick = { showRevoke = true }, enabled = !ui.busy) { Text("Revoke access") }
        }

        HorizontalDivider()
        Text("Settings", style = MaterialTheme.typography.titleMedium)

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("Upload on unmetered networks only (Wi-Fi)", Modifier.weight(1f))
            Switch(checked = ui.unmeteredOnly, onCheckedChange = { vm.setUnmeteredOnly(it) })
        }

        Text("Quality metric used to choose the compression level")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            QualityMetric.entries.forEach { metric ->
                FilterChip(
                    selected = ui.metric == metric,
                    onClick = { vm.setMetric(metric) },
                    label = { Text(metric.label) },
                )
            }
        }

        var sliderValue by remember(ui.metric) { mutableFloatStateOf(ui.threshold) }
        Text(
            "Minimum similarity: " + String.format(Locale.US, "%.2f", sliderValue) +
                " (higher = better quality, larger files)",
        )
        Slider(
            value = sliderValue,
            onValueChange = { sliderValue = it },
            onValueChangeFinished = { vm.setThreshold(sliderValue) },
            valueRange = ui.metric.minThreshold.toFloat()..ui.metric.maxThreshold.toFloat(),
        )
    }

    if (showRevoke) {
        AlertDialog(
            onDismissRequest = { showRevoke = false },
            title = { Text("Revoke access?") },
            text = {
                Text(
                    "ImageVault will stop, forget this device's server token and clear its local database. " +
                        "Do you also want to delete the photos already backed up in the cloud? " +
                        "If you keep them, this app can no longer manage them afterwards. " +
                        "Your original photos on this phone are never touched.",
                )
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = {
                        showRevoke = false
                        vm.revoke(deleteRemote = true)
                    }) { Text("Revoke and delete cloud copies") }
                    TextButton(onClick = {
                        showRevoke = false
                        vm.revoke(deleteRemote = false)
                    }) { Text("Revoke, keep cloud copies") }
                    TextButton(onClick = { showRevoke = false }) { Text("Cancel") }
                }
            },
        )
    }
}

@Composable
private fun StatRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.titleSmall)
    }
}

private fun openAppSettings(context: android.content.Context) {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
}

fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = -1
    while (value >= 1024 && unit < units.size - 1) {
        value /= 1024
        unit++
    }
    return String.format(Locale.US, "%.1f %s", value, units[unit])
}
