package com.garagedoor.v2.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.garagedoor.v2.data.GarageDevice
import com.garagedoor.v2.local.SavedWifiNetworkDto
import com.garagedoor.v2.local.ScannedWifiNetworkDto

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeviceConfigScreen(
    device: GarageDevice,
    savedNetworks: List<SavedWifiNetworkDto>,
    scannedNetworks: List<ScannedWifiNetworkDto>,
    isBusy: Boolean,
    isApRecoveryConnected: Boolean,
    apUsesSystemDialog: Boolean,
    statusMessage: String?,
    onDismissStatus: () -> Unit,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onConnectAp: (String) -> Unit,
    onDisconnectAp: () -> Unit,
    onScanWifi: () -> Unit,
    onSaveWifi: (String, String, Boolean) -> Unit,
    onDeleteWifi: (String) -> Unit,
    onUpdateDevice: (String, Boolean) -> Unit
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val canConfigure = (device.lanEndpoint != null || isApRecoveryConnected) && device.lanCredential != null
    var nameInput by rememberSaveable(device.id) { mutableStateOf(device.name) }
    var nameDirty by rememberSaveable(device.id) { mutableStateOf(false) }
    var sensorInverted by rememberSaveable(device.id) { mutableStateOf(device.sensorInverted) }
    var sensorInvertedDirty by rememberSaveable(device.id) { mutableStateOf(false) }
    var ssidInput by rememberSaveable { mutableStateOf("") }
    var wifiPasswordInput by rememberSaveable { mutableStateOf("") }
    var apPasswordInput by rememberSaveable(device.id) { mutableStateOf("") }

    LaunchedEffect(device.id, device.name) {
        if (!nameDirty) {
            nameInput = device.name
        }
    }
    LaunchedEffect(device.id, device.sensorInverted) {
        if (!sensorInvertedDirty) {
            sensorInverted = device.sensorInverted
        }
    }

    LaunchedEffect(statusMessage) {
        if (!statusMessage.isNullOrBlank()) {
            snackbarHostState.showSnackbar(statusMessage)
            onDismissStatus()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Configure ${device.name}") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (isBusy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            // LAN access card: requests are signed with this user's own key, issued by the device
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Local LAN Authentication", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = when {
                            isApRecoveryConnected ->
                                "Connected directly to GarageDoor-${device.id} (192.168.4.1)"
                            device.lanEndpoint != null ->
                                "Discovered via mDNS at ${device.lanEndpoint.host}:${device.lanEndpoint.port}"
                            else ->
                                "Device not currently visible on local WiFi (connect to home WiFi, or use Device AP Recovery below)."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = if (device.lanUserKey.isNullOrBlank()) {
                            "No LAN key from this device yet. The app asks for one while it is open; " +
                                "until the device issues it, commands go through the cloud."
                        } else {
                            "This device issued you a LAN key; it works while you keep your access."
                        },
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (canConfigure) {
                            OutlinedButton(
                                onClick = {
                                    nameDirty = false
                                    sensorInvertedDirty = false
                                    onRefresh()
                                },
                                enabled = !isBusy
                            ) {
                                Text("Refresh")
                            }
                        }
                        if (isApRecoveryConnected) {
                            OutlinedButton(
                                onClick = onDisconnectAp,
                                enabled = !isBusy
                            ) {
                                Text("Disconnect AP")
                            }
                        }
                    }
                }
            }

            // Direct AP recovery when the device is offline / not discovered via mDNS
            if (device.lanEndpoint == null && !isApRecoveryConnected) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Device AP Recovery", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = if (device.lanCredential == null) {
                                "No cached LAN key for this device. If it lost WiFi, hold its reset touch pad " +
                                    "for 10 seconds (fast blink) to factory-reset and re-adopt it."
                            } else if (apUsesSystemDialog) {
                                "If this device lost WiFi and is hosting GarageDoor-${device.id}, enter its " +
                                    "sticker AP password to connect directly and add a new WiFi network."
                            } else {
                                "If this device lost WiFi, join GarageDoor-${device.id} in Android WiFi settings " +
                                    "first, then tap Connect to add a new WiFi network."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (apUsesSystemDialog && device.lanCredential != null) {
                            OutlinedTextField(
                                value = apPasswordInput,
                                onValueChange = { apPasswordInput = it },
                                label = { Text("Sticker AP Password") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                enabled = !isBusy,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        Button(
                            onClick = { onConnectAp(apPasswordInput.trim()) },
                            enabled = !isBusy && device.lanCredential != null &&
                                (!apUsesSystemDialog || apPasswordInput.trim().length in 8..63)
                        ) {
                            Text("Connect to Device AP")
                        }
                    }
                }
            }

            // Device identity & sensor polarity
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Device Settings", style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(
                        value = nameInput,
                        onValueChange = {
                            nameInput = it
                            nameDirty = true
                        },
                        label = { Text("Friendly Name") },
                        singleLine = true,
                        enabled = canConfigure && !isBusy,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Invert Reed Sensor Polarity", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "Default: HIGH = Closed, LOW = Open",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = sensorInverted,
                            onCheckedChange = {
                                sensorInverted = it
                                sensorInvertedDirty = true
                            },
                            enabled = canConfigure && !isBusy
                        )
                    }
                    Button(
                        onClick = {
                            nameDirty = false
                            sensorInvertedDirty = false
                            onUpdateDevice(nameInput, sensorInverted)
                        },
                        enabled = canConfigure && !isBusy && nameInput.isNotBlank()
                    ) {
                        Text("Save Device Settings")
                    }
                }
            }

            // WiFi networks management
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("WiFi Networks", style = MaterialTheme.typography.titleMedium)
                        OutlinedButton(
                            onClick = onScanWifi,
                            enabled = canConfigure && !isBusy
                        ) {
                            Text("Scan")
                        }
                    }

                    if (savedNetworks.isEmpty()) {
                        Text(
                            "No saved networks loaded yet.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        for (net in savedNetworks) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("${net.ssid}${if (net.enabled) "" else " (disabled)"}")
                                IconButton(
                                    onClick = { onDeleteWifi(net.ssid) },
                                    enabled = canConfigure && !isBusy
                                ) {
                                    Icon(Icons.Filled.Delete, contentDescription = "Delete ${net.ssid}")
                                }
                            }
                        }
                    }

                    if (scannedNetworks.isNotEmpty()) {
                        Text("Nearby Networks (tap to select):", style = MaterialTheme.typography.labelMedium)
                        for (scan in scannedNetworks.take(8)) {
                            OutlinedButton(
                                onClick = { ssidInput = scan.ssid },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("${scan.ssid} (${scan.rssi} dBm, ${scan.encryption})")
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))
                    OutlinedTextField(
                        value = ssidInput,
                        onValueChange = { ssidInput = it },
                        label = { Text("SSID") },
                        singleLine = true,
                        enabled = canConfigure && !isBusy,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = wifiPasswordInput,
                        onValueChange = { wifiPasswordInput = it },
                        label = { Text("Password (blank keeps existing)") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        enabled = canConfigure && !isBusy,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = {
                            onSaveWifi(ssidInput.trim(), wifiPasswordInput, true)
                            wifiPasswordInput = ""
                        },
                        enabled = canConfigure && !isBusy && ssidInput.isNotBlank()
                    ) {
                        Text("Save WiFi Network")
                    }
                }
            }
        }
    }
}
