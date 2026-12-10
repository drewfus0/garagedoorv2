package com.garagedoor.v2.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.garagedoor.v2.data.DeviceAction
import com.garagedoor.v2.data.DoorState
import com.garagedoor.v2.data.GarageDevice

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    state: GarageUiState,
    onToggle: (GarageDevice) -> Unit,
    onCloudAction: (GarageDevice, DeviceAction) -> Unit,
    onOpenConfig: (String) -> Unit,
    onSignOut: () -> Unit,
    onDismissStatus: () -> Unit
) {
    val snackbarHostState = remember { SnackbarHostState() }
    var pendingConfirm by remember { mutableStateOf<Pair<GarageDevice, DeviceAction>?>(null) }

    LaunchedEffect(state.statusMessage) {
        val msg = state.statusMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            onDismissStatus()
        }
    }

    pendingConfirm?.let { (device, action) ->
        val isOta = action == DeviceAction.OTA_UPDATE
        AlertDialog(
            onDismissRequest = { pendingConfirm = null },
            title = { Text(if (isOta) "Check OTA Update?" else "Reboot ${device.name}?") },
            text = {
                Text(
                    if (isOta) {
                        "The controller will verify a newer SHA-256 signed firmware image over HTTPS and reboot only if valid."
                    } else {
                        "The ESP8266 will restart cleanly with the garage relay de-energized."
                    }
                )
            },
            confirmButton = {
                Button(onClick = {
                    pendingConfirm = null
                    onCloudAction(device, action)
                }) {
                    Text(if (isOta) "Check & Update" else "Reboot")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingConfirm = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(if (state.offlineLanMode) "Garage Doors (LAN)" else "RainbowGarage v2")
                },
                actions = {
                    TextButton(onClick = onSignOut) {
                        Text(if (state.offlineLanMode) "Sign in" else "Sign out")
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { innerPadding ->
        if (state.devices.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "No garage door controllers found yet",
                    style = MaterialTheme.typography.titleMedium
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Listening via mDNS (_garagedoor._tcp)" +
                        if (state.offlineLanMode) "." else " and Firebase Realtime Database.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(state.devices, key = { it.id }) { device ->
                    val coolingDown = (state.cooldownUntilByDevice[device.id] ?: 0L) > System.currentTimeMillis()
                    DeviceCard(
                        device = device,
                        coolingDown = coolingDown,
                        allowCloudActions = !state.offlineLanMode && state.user != null,
                        onToggle = { onToggle(device) },
                        onRequestOta = { pendingConfirm = device to DeviceAction.OTA_UPDATE },
                        onRequestReboot = { pendingConfirm = device to DeviceAction.REBOOT },
                        onOpenConfig = { onOpenConfig(device.id) }
                    )
                }
            }
        }
    }
}

@Composable
private fun DeviceCard(
    device: GarageDevice,
    coolingDown: Boolean,
    allowCloudActions: Boolean,
    onToggle: () -> Unit,
    onRequestOta: () -> Unit,
    onRequestReboot: () -> Unit,
    onOpenConfig: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = device.name, style = MaterialTheme.typography.titleLarge)
                    Text(
                        text = "ID: ${device.id}" +
                            (device.firmwareVersion?.let { " • v$it" } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onOpenConfig) {
                    Icon(Icons.Filled.Settings, contentDescription = "Configure ${device.name}")
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AssistChip(
                    onClick = {},
                    label = { Text(if (device.canUseLan) "LAN Direct" else "Cloud") }
                )
                AssistChip(
                    onClick = {},
                    label = { Text(if (device.isOnline()) "Online" else "Offline") }
                )
                device.rssi?.let { rssi ->
                    AssistChip(onClick = {}, label = { Text("$rssi dBm") })
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            val (bannerContainer, bannerText, doorLabel) = when (device.doorState) {
                DoorState.CLOSED -> Triple(
                    MaterialTheme.colorScheme.primaryContainer,
                    MaterialTheme.colorScheme.onPrimaryContainer,
                    "CLOSED • Secured"
                )
                DoorState.OPEN -> Triple(
                    MaterialTheme.colorScheme.errorContainer,
                    MaterialTheme.colorScheme.onErrorContainer,
                    "OPEN • Door Open"
                )
                DoorState.UNKNOWN -> Triple(
                    MaterialTheme.colorScheme.surfaceVariant,
                    MaterialTheme.colorScheme.onSurfaceVariant,
                    "UNKNOWN"
                )
            }

            Surface(
                color = bannerContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = doorLabel,
                    color = bannerText,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)
                )
            }

            device.ip?.let { ip ->
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "IP: $ip" + (device.lastAckStatus?.let { " • Last ack: $it" } ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            Button(
                onClick = onToggle,
                enabled = !coolingDown && (device.canUseLan || allowCloudActions),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
            ) {
                Text(if (coolingDown) "Cooling down…" else "Toggle Garage Door")
            }

            if (device.canUseLan || allowCloudActions) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onRequestOta,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Check OTA")
                    }
                    if (allowCloudActions) {
                        OutlinedButton(
                            onClick = onRequestReboot,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Reboot")
                        }
                    }
                }
            }
        }
    }
}
