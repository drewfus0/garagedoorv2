package com.garagedoor.v2.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.garagedoor.v2.BuildConfig

/**
 * Offers a newer APK (checked once per app launch). Normally it downloads and installs inside the
 * app; Android still asks the user to confirm. Falls back to the browser when an in-app install
 * can't work (no checksum, or a build signed with a different key).
 */
@Composable
fun UpdatePrompt(vm: UpdateViewModel = viewModel()) {
    val context = LocalContext.current
    val state by vm.state.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.onResume() }

    when (val s = state) {
        UpdateUiState.Hidden -> Unit

        is UpdateUiState.Offer -> {
            val update = s.update
            val inApp = vm.canInstallInApp(update)
            UpdateDialog(
                title = "Update available",
                text = buildString {
                    append("Version ${update.label()} is available (you have ${BuildConfig.VERSION_NAME}).")
                    update.sizeBytes?.let { append(" Download size: ${formatSize(it)}.") }
                    if (update.requiresReinstall) {
                        append("\n\nThis build is signed differently from the installed app. ")
                        append("Uninstall this app first, then install the download.")
                    }
                },
                confirm = if (inApp) "Update" else "Download",
                onConfirm = {
                    if (inApp) vm.startUpdate(update) else { openInBrowser(context, update.downloadUrl); vm.dismiss() }
                },
                dismiss = "Later",
                onDismiss = vm::dismiss,
            )
        }

        is UpdateUiState.Downloading -> AlertDialog(
            onDismissRequest = {},
            title = { Text("Downloading ${s.update.label()}") },
            text = {
                Column {
                    if (s.progress < 0f) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(progress = { s.progress }, modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(8.dp))
                        Text("${(s.progress * 100).toInt()}%")
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = vm::dismiss) { Text("Cancel") } },
        )

        is UpdateUiState.NeedsPermission -> UpdateDialog(
            title = "Allow updates",
            text = "To install updates, allow this app to install apps. " +
                "Turn on \"Allow from this source\", then come back; the update continues automatically.",
            confirm = "Open settings",
            onConfirm = vm::openPermissionSettings,
            dismiss = "Later",
            onDismiss = vm::dismiss,
        )

        is UpdateUiState.Installing -> AlertDialog(
            onDismissRequest = {},
            title = { Text("Installing ${s.update.label()}") },
            text = {
                Column {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    Text("Confirm the update when Android asks. The app restarts when it's done.")
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = vm::dismiss) { Text("Hide") } },
        )

        is UpdateUiState.Failed -> UpdateDialog(
            title = "Update failed",
            text = s.message,
            confirm = "Download in browser",
            onConfirm = { openInBrowser(context, s.update.downloadUrl); vm.dismiss() },
            dismiss = "Close",
            onDismiss = vm::dismiss,
        )
    }
}

@Composable
private fun UpdateDialog(
    title: String,
    text: String,
    confirm: String,
    onConfirm: () -> Unit,
    dismiss: String,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(dismiss) } },
    )
}

private fun AvailableUpdate.label() = versionName.ifBlank { "build $versionCode" }

private fun formatSize(bytes: Long): String =
    if (bytes >= 1024 * 1024) "%.1f MB".format(bytes / (1024.0 * 1024.0)) else "${bytes / 1024} KB"

private fun openInBrowser(context: Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        // No browser installed; nothing more we can do.
    }
}
