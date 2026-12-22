package com.garagedoor.v2

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.garagedoor.v2.data.SelfAccessState
import com.garagedoor.v2.enroll.AddDeviceScreen
import com.garagedoor.v2.ui.AllowlistScreen
import com.garagedoor.v2.ui.AuthScreen
import com.garagedoor.v2.ui.DashboardScreen
import com.garagedoor.v2.ui.DeviceConfigScreen
import com.garagedoor.v2.ui.GarageViewModel
import com.garagedoor.v2.ui.UserManagementScreen
import com.garagedoor.v2.update.UpdatePrompt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            RainbowGarageTheme {
                GarageRoot()
                UpdatePrompt()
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
                isApRecoveryConnected = state.isApRecoveryConnected,
                apUsesSystemDialog = state.apUsesSystemDialog,
                statusMessage = state.statusMessage,
                onDismissStatus = vm::clearStatusMessage,
                onBack = vm::closeDeviceConfig,
                onRefresh = { vm.refreshDeviceConfig(selectedDevice.id) },
                onConnectAp = { apPassword -> vm.connectToDeviceAp(selectedDevice, apPassword) },
                onDisconnectAp = vm::disconnectFromDeviceAp,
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

        state.user != null && state.selfAccess is SelfAccessState.Loading -> {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        }

        state.user != null && state.selfAccess is SelfAccessState.NotAllowlisted -> {
            val notAllowed = state.selfAccess as SelfAccessState.NotAllowlisted
            AllowlistScreen(
                uid = state.user!!.uid,
                email = state.user!!.email,
                defaultDisplayName = state.user!!.displayName,
                deviceDirectory = state.deviceDirectory,
                pendingRequest = notAllowed.pendingRequest ?: state.ownPendingRequest,
                isBusy = state.isUserActionBusy,
                statusMessage = state.statusMessage,
                onDismissStatus = vm::clearStatusMessage,
                onSubmitRequest = vm::submitAccessRequest,
                onCancelRequest = vm::cancelAccessRequest,
                onRetry = vm::retryAllowlistCheck,
                onSignOut = vm::signOut
            )
        }

        state.showAddDevice && (state.selfAccess as? SelfAccessState.Allowed)?.access?.isAdmin == true -> {
            AddDeviceScreen(onClose = vm::closeAddDevice)
        }

        state.showUserManagement && state.selfAccess is SelfAccessState.Allowed -> {
            val allowed = state.selfAccess as SelfAccessState.Allowed
            UserManagementScreen(
                actor = allowed.access,
                devices = state.devices,
                requests = state.accessRequests,
                users = state.allUsers,
                isBusy = state.isUserActionBusy,
                statusMessage = state.statusMessage,
                onDismissStatus = vm::clearStatusMessage,
                onBack = vm::closeUserManagement,
                onApproveRequest = vm::approveAccessRequest,
                onDenyRequest = vm::denyAccessRequest,
                onUpsertUserByUid = vm::upsertUserByUid,
                onUpdateUserRole = vm::updateUserRole,
                onUpdateUserDeviceLevel = vm::updateUserDeviceLevel,
                onRemoveUser = vm::removeUser
            )
        }

        else -> {
            DashboardScreen(
                state = state,
                onToggle = vm::toggleDevice,
                onCloudAction = vm::requestCloudAction,
                onOpenConfig = vm::openDeviceConfig,
                onOpenUsers = vm::openUserManagement,
                onOpenAddDevice = vm::openAddDevice,
                onRequestDoorAccess = vm::submitAccessRequest,
                onCancelOwnRequest = vm::cancelAccessRequest,
                onSignOut = {
                    if (state.offlineLanMode) vm.exitOfflineLanMode() else vm.signOut()
                },
                onDismissStatus = vm::clearStatusMessage,
                onPresenceTick = vm::presenceTick
            )
        }
    }
}
