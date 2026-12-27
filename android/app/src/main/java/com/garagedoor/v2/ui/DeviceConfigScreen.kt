package com.garagedoor.v2.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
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
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.garagedoor.v2.data.DeviceAction
import com.garagedoor.v2.data.DoorColor
import com.garagedoor.v2.data.DoorIcon
import com.garagedoor.v2.data.GarageDevice
import com.garagedoor.v2.local.SavedWifiNetworkDto
import com.garagedoor.v2.local.ScannedWifiNetworkDto
import com.garagedoor.v2.update.FirmwareVersions
import kotlinx.coroutines.delay

private enum class ResetLevel(val label: String, val description: String) {
    DEVICE(
        "Reset device",
        "Wipes adoption, Firebase login, and LAN keys while keeping saved WiFi networks."
    ),
    DEVICE_WIFI(
        "Reset + WiFi",
        "Wipes everything on the controller including saved WiFi; restarts into setup AP mode."
    ),
    DEVICE_WIFI_REVOKE(
        "Reset + WiFi + Revoke",
        "Sends a full device + WiFi reset, waits briefly for the controller to receive it, then asks to confirm revoking it from Firebase."
    ),
    REVOKE_NOW(
        "Revoke now (no wait)",
        "Immediately revokes Firebase access and removes this door without waiting for the controller (for offline or retired hardware)."
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun DeviceConfigScreen(
    device: GarageDevice,
    savedNetworks: List<SavedWifiNetworkDto>,
    scannedNetworks: List<ScannedWifiNetworkDto>,
    latestFirmwareByBoard: Map<String, String?>,
    offlineLanMode: Boolean,
    allowCloudActions: Boolean,
    isGlobalAdmin: Boolean,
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
    onUpdateDevice: (String, Boolean) -> Unit,
    onUpdateUi: (DoorColor, DoorIcon) -> Unit,
    onCloudAction: (DeviceAction) -> Unit,
    onRevokeDevice: () -> Unit
) {
    val snackbarHostState = remember { SnackbarHostState() }
    BackHandler(onBack = onBack)
    val canConfigure = (device.lanEndpoint != null || isApRecoveryConnected) && device.lanCredential != null
    val canEditAppearance = !offlineLanMode && allowCloudActions && device.accessLevel.canOtaReboot
    val canOtaReboot = offlineLanMode || device.accessLevel.canOtaReboot
    val firmwareUpdate = if (canOtaReboot) {
        FirmwareVersions.availableUpdate(
            device.firmwareVersion,
            latestFirmwareByBoard[device.board ?: FirmwareVersions.DEFAULT_OTA_BOARD]
        )
    } else null
    var pendingConfirm by remember { mutableStateOf<DeviceAction?>(null) }
    var selectedResetLevel by rememberSaveable(device.id) { mutableStateOf(ResetLevel.DEVICE) }
    var showConfirmReset by remember { mutableStateOf<ResetLevel?>(null) }
    var showConfirmRevoke by remember { mutableStateOf(false) }
    var revokeCountdownSec by remember(device.id) { mutableStateOf<Int?>(null) }
    var preResetAckId by remember(device.id) { mutableStateOf<String?>(null) }

    LaunchedEffect(revokeCountdownSec) {
        val sec = revokeCountdownSec ?: return@LaunchedEffect
        if (sec <= 0) {
            revokeCountdownSec = null
            showConfirmRevoke = true
        } else {
            delay(1_000L)
            revokeCountdownSec = sec - 1
        }
    }

    LaunchedEffect(revokeCountdownSec, device.lastAckId, device.lastAckStatus) {
        if (revokeCountdownSec != null &&
            device.lastAckStatus == "factory_resetting" &&
            device.lastAckId != preResetAckId
        ) {
            revokeCountdownSec = null
            showConfirmRevoke = true
        }
    }

    showConfirmReset?.let { level ->
        val keepWifi = level == ResetLevel.DEVICE
        AlertDialog(
            onDismissRequest = { showConfirmReset = null },
            title = { Text(if (keepWifi) "Reset ${device.name} (keep WiFi)?" else "Reset ${device.name} + WiFi?") },
            text = {
                Text(
                    if (keepWifi) {
                        "The controller will wipe its adoption, Firebase login, and LAN keys while keeping saved WiFi networks, then reboot."
                    } else {
                        "The controller will wipe its adoption, Firebase login, LAN keys, and all saved WiFi networks, then reboot into setup AP mode."
                    }
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        showConfirmReset = null
                        preResetAckId = device.lastAckId
                        onCloudAction(if (keepWifi) DeviceAction.FACTORY_RESET_KEEP_WIFI else DeviceAction.FACTORY_RESET)
                        if (level == ResetLevel.DEVICE_WIFI_REVOKE) {
                            revokeCountdownSec = 10
                        }
                    }
                ) {
                    Text(if (keepWifi) "Reset Device" else "Reset Device + WiFi")
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmReset = null }) { Text("Cancel") }
            }
        )
    }

    if (showConfirmRevoke) {
        AlertDialog(
            onDismissRequest = { showConfirmRevoke = false },
            title = { Text("Revoke & remove ${device.name}?") },
            text = {
                Text(
                    "This immediately revokes the device's Firebase credentials, deletes its RTDB node, " +
                        "and removes it from all users' dashboards."
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        showConfirmRevoke = false
                        onRevokeDevice()
                    }
                ) {
                    Text("Revoke & Remove")
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmRevoke = false }) { Text("Cancel") }
            }
        )
    }
    var nameInput by rememberSaveable(device.id) { mutableStateOf(device.name) }
    var nameDirty by rememberSaveable(device.id) { mutableStateOf(false) }
    var sensorInverted by rememberSaveable(device.id) { mutableStateOf(device.sensorInverted) }
    var sensorInvertedDirty by rememberSaveable(device.id) { mutableStateOf(false) }
    var ssidInput by rememberSaveable { mutableStateOf("") }
    var wifiPasswordInput by rememberSaveable { mutableStateOf("") }
    var apPasswordInput by rememberSaveable(device.id) { mutableStateOf(device.apPassword.orEmpty()) }
    var apPasswordDirty by rememberSaveable(device.id) { mutableStateOf(false) }

    LaunchedEffect(device.id, device.apPassword) {
        if (!apPasswordDirty && !device.apPassword.isNullOrBlank()) {
            apPasswordInput = device.apPassword
        }
    }

    pendingConfirm?.let { action ->
        val (title, message, confirmLabel) = when (action) {
            DeviceAction.OTA_UPDATE -> Triple(
                if (firmwareUpdate != null) "Update ${device.name} to v$firmwareUpdate?" else "Check OTA Update?",
                "The controller downloads a newer firmware image over HTTPS and installs it only if its SHA-256 and release signature are valid.",
                if (firmwareUpdate != null) "Update" else "Check & Update"
            )
            DeviceAction.LAN_RECHECK -> Triple(
                "Re-check LAN keys on ${device.name}?",
                "The controller checks every user's LAN key against their current access now, revoking or downgrading any that changed.",
                "Re-check"
            )
            else -> Triple(
                "Reboot ${device.name}?",
                "The controller will restart cleanly with the garage relay de-energized.",
                "Reboot"
            )
        }
        AlertDialog(
            onDismissRequest = { pendingConfirm = null },
            title = { Text(title) },
            text = { Text(message) },
            confirmButton = {
                Button(onClick = {
                    pendingConfirm = null
                    onCloudAction(action)
                }) {
                    Text(confirmLabel)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingConfirm = null }) {
                    Text("Cancel")
                }
            }
        )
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

            // Appearance card (Color & Icon, synced via RTDB)
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Appearance", style = MaterialTheme.typography.titleMedium)
                    if (!canEditAppearance) {
                        Text(
                            text = if (offlineLanMode) {
                                "Connect to cloud to change door color and icon."
                            } else {
                                "Ask an admin or device manager to change this door's color or icon."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text("Color", style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        for (color in DoorColor.entries) {
                            val selected = device.ui.color == color
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(Color(color.lightArgb))
                                    .then(
                                        if (selected) {
                                            Modifier.border(3.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                                        } else {
                                            Modifier
                                        }
                                    )
                                    .semantics { contentDescription = color.label }
                                    .clickable(enabled = canEditAppearance && !isBusy) {
                                        if (!selected) onUpdateUi(color, device.ui.icon)
                                    }
                            )
                        }
                    }

                    Text("Icon", style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        for (icon in DoorIcon.entries) {
                            val selected = device.ui.icon == icon
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    if (!selected) onUpdateUi(device.ui.color, icon)
                                },
                                enabled = canEditAppearance && !isBusy,
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(icon.drawableRes()),
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                },
                                label = { Text(icon.label) }
                            )
                        }
                    }
                }
            }

            // Maintenance actions (OTA, Reboot, Re-check LAN Keys)
            val showOta = canOtaReboot && (device.canUseLan || allowCloudActions)
            val canLocalReboot = (device.canUseLan || isApRecoveryConnected) && !device.lanCredential.isNullOrBlank()
            val showReboot = canOtaReboot && (canLocalReboot || allowCloudActions)
            val showRecheck = allowCloudActions && device.accessLevel.canManageUsers
            if (showOta || showReboot || showRecheck) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Maintenance", style = MaterialTheme.typography.titleMedium)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (showOta) {
                                if (firmwareUpdate != null) {
                                    Button(
                                        onClick = { pendingConfirm = DeviceAction.OTA_UPDATE },
                                        enabled = !isBusy
                                    ) {
                                        Text("Update to v$firmwareUpdate")
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = { pendingConfirm = DeviceAction.OTA_UPDATE },
                                        enabled = !isBusy
                                    ) {
                                        Text("Check OTA")
                                    }
                                }
                            }
                            if (showReboot) {
                                OutlinedButton(
                                    onClick = { pendingConfirm = DeviceAction.REBOOT },
                                    enabled = !isBusy
                                ) {
                                    Text("Reboot")
                                }
                            }
                            if (showRecheck) {
                                OutlinedButton(
                                    onClick = { pendingConfirm = DeviceAction.LAN_RECHECK },
                                    enabled = !isBusy
                                ) {
                                    Text("Re-check LAN Keys")
                                }
                            }
                        }
                    }
                }
            }

            // Device Info / Diagnostics card (moved off dashboard)
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Device Info", style = MaterialTheme.typography.titleMedium)
                    Text("Device ID: ${device.id}", style = MaterialTheme.typography.bodySmall)
                    val fwText = (device.firmwareVersion?.let { "v$it" } ?: "—") +
                        (firmwareUpdate?.let { " (v$it available)" } ?: "")
                    Text(
                        text = "Firmware: $fwText",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (firmwareUpdate != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                    )
                    Text("Local IP: ${device.ip ?: "—"}", style = MaterialTheme.typography.bodySmall)
                    val wifiLabel = when {
                        !device.ssid.isNullOrBlank() && device.rssi != null -> "${device.ssid} (${device.rssi} dBm)"
                        !device.ssid.isNullOrBlank() -> device.ssid
                        device.rssi != null -> "${device.rssi} dBm"
                        else -> "—"
                    }
                    Text("WiFi: $wifiLabel", style = MaterialTheme.typography.bodySmall)
                    device.lastAckStatus?.let { ack ->
                        Text("Last ack: $ack", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            // LAN access card: requests are signed with this user's own key, issued by the device
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Local LAN Authentication", style = MaterialTheme.typography.titleMedium)
                        StatusPill(
                            label = if (device.lanUserKey.isNullOrBlank()) "No Key" else "Key Active",
                            active = !device.lanUserKey.isNullOrBlank(),
                            activeBg = StatusPalette.localBg(),
                            activeFg = StatusPalette.localFg()
                        )
                    }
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
                                if (!device.apPassword.isNullOrBlank()) {
                                    "If this device lost WiFi and is hosting GarageDoor-${device.id}, its saved " +
                                        "AP password is ready — tap Connect to add a new WiFi network."
                                } else {
                                    "If this device lost WiFi and is hosting GarageDoor-${device.id}, enter its " +
                                        "setup AP password to connect directly and add a new WiFi network."
                                }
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
                                onValueChange = {
                                    apPasswordInput = it
                                    apPasswordDirty = true
                                },
                                label = {
                                    Text(if (!device.apPassword.isNullOrBlank()) "Device AP Password (saved)" else "Device AP Password")
                                },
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

            // Reset / Revoke Device (Global Admin only)
            if (isGlobalAdmin && allowCloudActions && !offlineLanMode) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("Reset / Revoke Device", style = MaterialTheme.typography.titleMedium)

                        val countdown = revokeCountdownSec
                        if (countdown != null) {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = "Reset sent — waiting ${countdown}s for device to receive it…",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(
                                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                                            onClick = {
                                                revokeCountdownSec = null
                                                showConfirmRevoke = true
                                            }
                                        ) {
                                            Text("Revoke Now")
                                        }
                                        OutlinedButton(onClick = { revokeCountdownSec = null }) {
                                            Text("Cancel Revoke")
                                        }
                                    }
                                }
                            }
                        } else {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                for (level in ResetLevel.entries) {
                                    FilterChip(
                                        selected = selectedResetLevel == level,
                                        onClick = { selectedResetLevel = level },
                                        label = { Text(level.label) }
                                    )
                                }
                            }
                            Text(
                                text = selectedResetLevel.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                                enabled = !isBusy,
                                onClick = {
                                    if (selectedResetLevel == ResetLevel.REVOKE_NOW) {
                                        showConfirmRevoke = true
                                    } else {
                                        showConfirmReset = selectedResetLevel
                                    }
                                }
                            ) {
                                Text("Continue")
                            }
                        }
                    }
                }
            }
        }
    }
}
