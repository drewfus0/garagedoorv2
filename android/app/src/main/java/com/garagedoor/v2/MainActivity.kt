package com.garagedoor.v2

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.garagedoor.v2.data.CloudSyncState
import com.garagedoor.v2.ui.AllowlistScreen
import com.garagedoor.v2.ui.AuthScreen
import com.garagedoor.v2.ui.DashboardScreen
import com.garagedoor.v2.ui.DeviceConfigScreen
import com.garagedoor.v2.ui.GarageViewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            RainbowGarageTheme {
                GarageRoot()
            }
        }
    }
}

@Composable
private fun RainbowGarageTheme(content: @Composable () -> Unit) {
    val colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
    MaterialTheme(colorScheme = colors, content = content)
}

@Composable
private fun GarageRoot(vm: GarageViewModel = viewModel()) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val webClientId = runCatching {
        val resId = context.resources.getIdentifier("default_web_client_id", "string", context.packageName)
        if (resId != 0) context.getString(resId) else ""
    }.getOrDefault("")

    val selectedDevice = state.selectedConfigDeviceId?.let { id ->
        state.devices.firstOrNull { it.id == id }
    }

    when {
        selectedDevice != null -> {
            DeviceConfigScreen(
                device = selectedDevice,
                savedNetworks = state.savedWifiNetworks,
                scannedNetworks = state.scannedWifiNetworks,
                isBusy = state.isConfigBusy,
                statusMessage = state.statusMessage,
                onDismissStatus = vm::clearStatusMessage,
                onBack = vm::closeDeviceConfig,
                onSaveManualSecret = { vm.saveManualSecret(selectedDevice.id, it) },
                onRefresh = { vm.refreshDeviceConfig(selectedDevice.id) },
                onScanWifi = { vm.scanWifi(selectedDevice) },
                onSaveWifi = { ssid, pass, enabled -> vm.saveWifiNetwork(selectedDevice, ssid, pass, enabled) },
                onDeleteWifi = { ssid -> vm.deleteWifiNetwork(selectedDevice, ssid) },
                onUpdateDevice = { name, inverted -> vm.updateDeviceSettings(selectedDevice, name, inverted) }
            )
        }

        state.user == null && !state.offlineLanMode -> {
            AuthScreen(
                isSigningIn = state.isSigningIn,
                errorMessage = state.authError,
                onEmailSignIn = vm::signInWithEmail,
                onGoogleSignIn = { vm.signInWithGoogle(context, webClientId) },
                onOfflineLanMode = vm::enterOfflineLanMode
            )
        }

        state.user != null && state.cloudState is CloudSyncState.PermissionDenied -> {
            AllowlistScreen(
                uid = state.user!!.uid,
                email = state.user!!.email,
                onRetry = vm::retryAllowlistCheck,
                onSignOut = vm::signOut
            )
        }

        else -> {
            DashboardScreen(
                state = state,
                onToggle = vm::toggleDevice,
                onCloudAction = vm::requestCloudAction,
                onOpenConfig = vm::openDeviceConfig,
                onSignOut = {
                    if (state.offlineLanMode) vm.exitOfflineLanMode() else vm.signOut()
                },
                onDismissStatus = vm::clearStatusMessage
            )
        }
    }
}
