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
    statusMessage: String?,
    onDismissStatus: () -> Unit,
    onBack: () -> Unit,
    onSaveManualSecret: (String) -> Unit,
    onRefresh: () -> Unit,
    onScanWifi: () -> Unit,
    onSaveWifi: (String, String, Boolean) -> Unit,
    onDeleteWifi: (String) -> Unit,
    onUpdateDevice: (String, Boolean) -> Unit
) {
    val snackbarHostState = remember { SnackbarHostState() }
    var secretInput by rememberSaveable(device.id) { mutableStateOf(device.localSecret.orEmpty()) }
    var secretDirty by rememberSaveable(device.id) { mutableStateOf(false) }
    var nameInput by rememberSaveable(device.id) { mutableStateOf(device.name) }
    var nameDirty by rememberSaveable(device.id) { mutableStateOf(false) }
    var sensorInverted by rememberSaveable(device.id) { mutableStateOf(device.sensorInverted) }
    var sensorInvertedDirty by rememberSaveable(device.id) { mutableStateOf(false) }
    var ssidInput by rememberSaveable { mutableStateOf("") }
    var wifiPasswordInput by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(device.id, device.localSecret) {
        if (!secretDirty) {
            secretInput = device.localSecret.orEmpty()
        }
    }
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

            // Local HMAC Secret card
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Local LAN Authentication", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = if (device.lanEndpoint != null) {
                            "Discovered via mDNS at ${device.lanEndpoint.host}:${device.lanEndpoint.port}"
                        } else {
                            "Device not currently visible on local WiFi (connect to home WiFi to edit LAN settings)."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = secretInput,
                        onValueChange = {
                            secretInput = it
                            secretDirty = true
                        },
                        label = { Text("64-char Local Secret") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                secretDirty = false
                                onSaveManualSecret(secretInput)
                            },
                            enabled = secretInput.trim().length == 64
                        ) {
                            Text("Save Secret")
                        }
                        if (device.canUseLan) {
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
                        enabled = device.canUseLan && !isBusy,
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
                            enabled = device.canUseLan && !isBusy
                        )
                    }
                    Button(
                        onClick = {
                            nameDirty = false
                            sensorInvertedDirty = false
                            onUpdateDevice(nameInput, sensorInverted)
                        },
                        enabled = device.canUseLan && !isBusy && nameInput.isNotBlank()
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
                            enabled = device.canUseLan && !isBusy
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
                                    enabled = device.canUseLan && !isBusy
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
                        enabled = device.canUseLan && !isBusy,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = wifiPasswordInput,
                        onValueChange = { wifiPasswordInput = it },
                        label = { Text("Password (blank keeps existing)") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        enabled = device.canUseLan && !isBusy,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = {
                            onSaveWifi(ssidInput.trim(), wifiPasswordInput, true)
                            wifiPasswordInput = ""
                        },
                        enabled = device.canUseLan && !isBusy && ssidInput.isNotBlank()
                    ) {
                        Text("Save WiFi Network")
                    }
                }
            }
        }
    }
}
