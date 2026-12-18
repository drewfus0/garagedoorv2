package com.garagedoor.v2.update

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.garagedoor.v2.BuildConfig

/**
 * Checks the website for a newer APK once per app launch and offers to download it.
 * The download opens in the browser; Android's installer takes it from there.
 */
@Composable
fun UpdatePrompt() {
    val context = LocalContext.current
    var update by remember { mutableStateOf<AvailableUpdate?>(null) }
    // Survives rotation so "Later" isn't undone by recreating the activity.
    var answered by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (answered) return@LaunchedEffect
        update = UpdateChecker(
            manifestUrl = BuildConfig.UPDATE_MANIFEST_URL,
            installedVersionCode = BuildConfig.VERSION_CODE,
            installedVariant = BuildConfig.BUILD_TYPE,
        ).check()
    }

    val available = update?.takeUnless { answered } ?: return
    val versionLabel = available.versionName.ifBlank { "build ${available.versionCode}" }
    AlertDialog(
        onDismissRequest = { answered = true },
        title = { Text("Update available") },
        text = {
            Text(
                buildString {
                    append("Version $versionLabel is available (you have ${BuildConfig.VERSION_NAME}). ")
                    append("Download it, then open the file to install.")
                    if (available.requiresReinstall) {
                        append("\n\nThis build is signed differently from the installed app. ")
                        append("Uninstall this app first, then install the download.")
                    }
                }
            )
        },
        confirmButton = {
            TextButton(onClick = {
                answered = true
                try {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(available.downloadUrl))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (_: ActivityNotFoundException) {
                    // No browser installed; nothing more we can do.
                }
            }) { Text("Download") }
        },
        dismissButton = {
            TextButton(onClick = { answered = true }) { Text("Later") }
        },
    )
}
