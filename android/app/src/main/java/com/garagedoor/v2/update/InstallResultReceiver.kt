package com.garagedoor.v2.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.widget.Toast
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Receives [PackageInstaller] session results for self-updates started by [UpdateInstaller]. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // Android's own "Do you want to update this app?" screen.
                val confirm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirm != null) {
                    context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } else {
                    report(context, "Android did not show the install prompt")
                }
            }
            // On success Android replaces and restarts the app, so there is nothing to show.
            PackageInstaller.STATUS_SUCCESS -> Unit
            else -> {
                val reason = when (status) {
                    PackageInstaller.STATUS_FAILURE_ABORTED -> null // user tapped Cancel
                    PackageInstaller.STATUS_FAILURE_CONFLICT,
                    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                        "Update is signed differently from this app. Uninstall this app, then install it from the website."
                    PackageInstaller.STATUS_FAILURE_STORAGE -> "Not enough storage to install the update"
                    else -> intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "Update failed"
                }
                if (reason != null) report(context, reason) else lastError.value = INSTALL_CANCELLED
            }
        }
    }

    private fun report(context: Context, message: String) {
        lastError.value = message
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        const val INSTALL_CANCELLED = "cancelled"
        private val lastError = MutableStateFlow<String?>(null)

        /** The last install failure (or [INSTALL_CANCELLED]), for the update dialog to react to. */
        val installError: StateFlow<String?> = lastError.asStateFlow()

        fun clearError() {
            lastError.value = null
        }
    }
}
