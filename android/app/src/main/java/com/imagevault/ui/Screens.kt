package com.imagevault.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.imagevault.media.Permissions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun ImageVaultApp(vm: MainViewModel) {
    val ui by vm.ui.collectAsState()
    if (!ui.consented) SetupScreen(vm) else HomeScreen(vm, ui)
}

// ------------------------------------------------------------------ consent (short)

@Composable
fun SetupScreen(vm: MainViewModel) {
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
            .padding(28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Mustiraja", style = MaterialTheme.typography.headlineLarge)
        Text(
            "Your photos are scanned, compressed and uploaded to your cloud storage in the background. " +
                "Originals are never changed.",
            modifier = Modifier.padding(vertical = 16.dp),
            style = MaterialTheme.typography.bodyLarge,
        )
        if (denied) {
            Text(
                "Photo access is needed. Nothing was started.",
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(bottom = 8.dp),
            )
            OutlinedButton(onClick = { openAppSettings(context) }, modifier = Modifier.padding(bottom = 8.dp)) {
                Text("Open app settings")
            }
        }
        Button(
            onClick = { launcher.launch(Permissions.requestList()) },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Agree and start") }
    }
}

// ------------------------------------------------------------------ home: picture slideshow

@Composable
fun HomeScreen(vm: MainViewModel, ui: UiState) {
    val context = LocalContext.current
    val images by vm.images.collectAsState()
    var showRevoke by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        vm.refresh()
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (images.isEmpty()) {
            Text(
                "Mustiraja",
                color = Color.White,
                style = MaterialTheme.typography.headlineLarge,
                modifier = Modifier.align(Alignment.Center),
            )
        } else {
            Slideshow(images)
        }

        Box(Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(12.dp)) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.4f))
                    .clickable { menuOpen = true },
                contentAlignment = Alignment.Center,
            ) {
                Text("⋮", color = Color.White, style = MaterialTheme.typography.titleLarge)
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(
                    text = { Text(if (ui.paused) "Resume backup" else "Pause backup") },
                    onClick = {
                        menuOpen = false
                        if (ui.paused) vm.resume() else vm.pause()
                    },
                )
                DropdownMenuItem(
                    text = { Text(if (ui.unmeteredOnly) "✓ Wi-Fi only" else "Wi-Fi only") },
                    onClick = {
                        menuOpen = false
                        vm.setUnmeteredOnly(!ui.unmeteredOnly)
                    },
                )
                DropdownMenuItem(
                    text = { Text("Revoke access") },
                    onClick = {
                        menuOpen = false
                        showRevoke = true
                    },
                )
            }
        }

        if (ui.paused) {
            Text(
                "Backup paused",
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .safeDrawingPadding()
                    .padding(16.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.4f))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }

        Column(
            Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ui.message?.let { message ->
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                    Column(Modifier.padding(12.dp)) {
                        Text(message)
                        TextButton(onClick = { vm.dismissMessage() }) { Text("Dismiss") }
                    }
                }
            }
            if (ui.busy) {
                Card { Text("Revoking access…", Modifier.padding(12.dp)) }
            }
            if (!ui.hasAccess) {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Photo access is off, so backup is stopped.")
                        Button(onClick = { permissionLauncher.launch(Permissions.requestList()) }) { Text("Grant access") }
                    }
                }
            } else if (ui.partialAccess) {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Only the photos you selected are backed up.")
                        OutlinedButton(onClick = { openAppSettings(context) }) { Text("Allow all photos") }
                    }
                }
            }
        }
    }

    if (showRevoke) {
        AlertDialog(
            onDismissRequest = { showRevoke = false },
            title = { Text("Revoke access?") },
            text = {
                Text(
                    "Mustiraja will stop, forget this device's server token and clear its local data. " +
                        "Also delete the photos already backed up in the cloud? " +
                        "If you keep them, this app can no longer manage them. " +
                        "Photos on this phone are never touched.",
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
private fun Slideshow(files: List<File>) {
    val pager = rememberPagerState(pageCount = { files.size })
    LaunchedEffect(files.size) {
        while (true) {
            delay(4_000)
            if (files.size > 1) pager.animateScrollToPage((pager.currentPage + 1) % files.size)
        }
    }
    HorizontalPager(state = pager, modifier = Modifier.fillMaxSize()) { page ->
        SlideImage(files[page])
    }
}

@Composable
private fun SlideImage(file: File) {
    val bitmap by produceState<ImageBitmap?>(null, file) {
        value = withContext(Dispatchers.IO) { ImageStore.decodeSampled(file, 1600)?.asImageBitmap() }
    }
    bitmap?.let {
        Image(
            bitmap = it,
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop,
        )
    }
}

private fun openAppSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
}
