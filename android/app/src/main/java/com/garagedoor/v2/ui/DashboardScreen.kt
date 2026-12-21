package com.garagedoor.v2.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddCircle
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import com.garagedoor.v2.data.DeviceAccessLevel
import com.garagedoor.v2.data.DeviceAction
import com.garagedoor.v2.data.DoorState
import com.garagedoor.v2.data.GarageDevice
import com.garagedoor.v2.data.SelfAccessState
import com.garagedoor.v2.data.ToggleActivity
import com.garagedoor.v2.data.DevicePresence
import com.garagedoor.v2.data.ToggleEvent
import com.garagedoor.v2.update.FirmwareVersions

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun DashboardScreen(
    state: GarageUiState,
    onToggle: (GarageDevice) -> Unit,
    onCloudAction: (GarageDevice, DeviceAction) -> Unit,
    onOpenConfig: (String) -> Unit,
    onOpenUsers: () -> Unit,
    onOpenAddDevice: () -> Unit,
    onRequestDoorAccess: (String, String, String?, DeviceAccessLevel?) -> Unit,
    onCancelOwnRequest: () -> Unit,
    onSignOut: () -> Unit,
    onDismissStatus: () -> Unit,
    onPresenceTick: () -> Unit = {}
) {
    val snackbarHostState = remember { SnackbarHostState() }
    // Presence pings and the "Last toggled" clock, only while the dashboard is in the foreground.
    val lifecycleOwner = LocalLifecycleOwner.current
    var nowSec by remember { mutableStateOf(System.currentTimeMillis() / 1000L) }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                onPresenceTick()
                nowSec = System.currentTimeMillis() / 1000L
                delay(2_000L)
            }
        }
    }
    var pendingConfirm by remember { mutableStateOf<Pair<GarageDevice, DeviceAction>?>(null) }
    var showRequestDoorDialog by remember { mutableStateOf(false) }
    // Newer published firmware a device would install on an OTA check, for users who can start one.
    fun firmwareUpdateFor(device: GarageDevice): String? {
        if (!state.offlineLanMode && !device.accessLevel.canOtaReboot) return null
        val latest = state.latestFirmwareByBoard[device.board ?: FirmwareVersions.DEFAULT_OTA_BOARD]
        return FirmwareVersions.availableUpdate(device.firmwareVersion, latest)
    }

    LaunchedEffect(state.statusMessage) {
        val msg = state.statusMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            onDismissStatus()
        }
    }

    pendingConfirm?.let { (device, action) ->
        val (title, message, confirmLabel) = when (action) {
            DeviceAction.OTA_UPDATE -> {
                val update = firmwareUpdateFor(device)
                Triple(
                    if (update != null) "Update ${device.name} to v$update?" else "Check OTA Update?",
                    "The controller downloads a newer firmware image over HTTPS and installs it only if its SHA-256 and release signature are valid.",
                    if (update != null) "Update" else "Check & Update"
                )
            }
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
                    onCloudAction(device, action)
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

    val allowedAccess = (state.selfAccess as? SelfAccessState.Allowed)?.access
    // Names of other users are only known to viewers who can list users (admins, managers).
    val userNames = remember(state.allUsers) {
        state.allUsers.associate { u -> u.uid to u.displayName.ifBlank { u.email }.ifBlank { "another user" } }
    }
    val canManageUsers = !state.offlineLanMode && allowedAccess?.canManageAnyUsers == true
    val canRequestDoor = !state.offlineLanMode && allowedAccess != null && !allowedAccess.isAdmin
    val canAddDevice = !state.offlineLanMode && allowedAccess?.isAdmin == true

    if (showRequestDoorDialog && allowedAccess != null) {
        var selectedDeviceId by remember { mutableStateOf(state.deviceDirectory.firstOrNull()?.id) }
        var selectedLevel by remember { mutableStateOf(DeviceAccessLevel.TOGGLE) }
        var noteInput by remember { mutableStateOf("") }
        val displayName = allowedAccess.displayName.ifBlank {
            state.user?.displayName?.takeIf { it.isNotBlank() } ?: state.user?.email ?: allowedAccess.uid
        }

        AlertDialog(
            onDismissRequest = { showRequestDoorDialog = false },
            title = { Text("Request Door Access") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (state.deviceDirectory.isNotEmpty()) {
                        Text("Garage Door", style = MaterialTheme.typography.labelLarge)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            for (entry in state.deviceDirectory) {
                                FilterChip(
                                    selected = selectedDeviceId == entry.id,
                                    onClick = { selectedDeviceId = entry.id },
                                    label = { Text(entry.name) }
                                )
                            }
                        }
                    } else {
                        Text(
                            "No doors listed in directory yet; an admin can still assign your door.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Text("Desired Access Level", style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        for (level in listOf(
                            DeviceAccessLevel.TOGGLE,
                            DeviceAccessLevel.OTA_REBOOT,
                            DeviceAccessLevel.MANAGE_USERS
                        )) {
                            FilterChip(
                                selected = selectedLevel == level,
                                onClick = { selectedLevel = level },
                                label = { Text(level.label) }
                            )
                        }
                    }
                    OutlinedTextField(
                        value = noteInput,
                        onValueChange = { noteInput = it },
                        label = { Text("Note for Admin (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    showRequestDoorDialog = false
                    onRequestDoorAccess(displayName, noteInput, selectedDeviceId, selectedLevel)
                }) {
                    Text("Send Request")
                }
            },
            dismissButton = {
                TextButton(onClick = { showRequestDoorDialog = false }) { Text("Cancel") }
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
                    if (canRequestDoor) {
                        IconButton(onClick = { showRequestDoorDialog = true }) {
                            Icon(Icons.Filled.Add, contentDescription = "Request Door Access")
                        }
                    }
                    if (canAddDevice) {
                        IconButton(onClick = onOpenAddDevice) {
                            Icon(Icons.Filled.AddCircle, contentDescription = "Add Device")
                        }
                    }
                    if (canManageUsers) {
                        IconButton(onClick = onOpenUsers) {
                            BadgedBox(
                                badge = {
                                    if (state.accessRequests.isNotEmpty()) {
                                        Badge { Text("${state.accessRequests.size}") }
                                    }
                                }
                            ) {
                                Icon(Icons.Filled.Group, contentDescription = "Manage Users")
                            }
                        }
                    }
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
                val ownReq = state.ownPendingRequest
                if (canRequestDoor && ownReq != null) {
                    item(key = "__pending_request__") {
                        val targetName = ownReq.requestedDeviceId?.let { reqId ->
                            state.deviceDirectory.firstOrNull { it.id == reqId }?.name ?: reqId
                        } ?: "Any door"
                        val lvl = (ownReq.requestedLevel ?: DeviceAccessLevel.TOGGLE).label
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Pending Door Request",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                    Text(
                                        text = "$targetName ($lvl)",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                                TextButton(onClick = onCancelOwnRequest) {
                                    Text("Cancel")
                                }
                            }
                        }
                    }
                }
                items(state.devices, key = { it.id }) { device ->
                    val coolingDown = (state.cooldownUntilByDevice[device.id] ?: 0L) > System.currentTimeMillis()
                    val recentToggle = ToggleActivity.latest(
                        device = device,
                        myUid = state.user?.uid,
                        ownLanToggleAtMs = state.ownLanToggleAtMs[device.id],
                        userNames = userNames
                    )
                    DeviceCard(
                        device = device,
                        recentToggle = recentToggle,
                        presence = state.presenceByDevice[device.id],
                        lastToggle = ToggleActivity.lastToggleSummary(device, state.user?.uid, userNames),
                        nowSec = nowSec,
                        firmwareUpdate = firmwareUpdateFor(device),
                        coolingDown = coolingDown,
                        offlineLanMode = state.offlineLanMode,
                        allowCloudActions = !state.offlineLanMode && state.user != null,
                        onToggle = { onToggle(device) },
                        onRequestOta = { pendingConfirm = device to DeviceAction.OTA_UPDATE },
                        onRequestReboot = { pendingConfirm = device to DeviceAction.REBOOT },
                        onRequestLanRecheck = { pendingConfirm = device to DeviceAction.LAN_RECHECK },
                        onOpenConfig = { onOpenConfig(device.id) }
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DeviceCard(
    device: GarageDevice,
    recentToggle: ToggleEvent?,
    presence: DevicePresence.Presence?,
    lastToggle: ToggleActivity.LastToggleSummary?,
    nowSec: Long,
    firmwareUpdate: String?,
    coolingDown: Boolean,
    offlineLanMode: Boolean,
    allowCloudActions: Boolean,
    onToggle: () -> Unit,
    onRequestOta: () -> Unit,
    onRequestReboot: () -> Unit,
    onRequestLanRecheck: () -> Unit,
    onOpenConfig: () -> Unit
) {
    val canToggle = offlineLanMode || device.accessLevel.canToggle
    val canOtaReboot = offlineLanMode || device.accessLevel.canOtaReboot
    val canConfigure = offlineLanMode || device.accessLevel.canOtaReboot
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
                    // The "toggled by" status briefly takes the ID line's place, so it needs no space of its own.
                    RecentToggleLine(
                        deviceId = device.id,
                        event = recentToggle,
                        idText = "ID: ${device.id}" + (device.firmwareVersion?.let { " • v$it" } ?: "")
                    )
                    firmwareUpdate?.let {
                        Text(
                            text = "Firmware v$it available",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                if (canConfigure) {
                    IconButton(onClick = onOpenConfig) {
                        Icon(Icons.Filled.Settings, contentDescription = "Configure ${device.name}")
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                AssistChip(
                    onClick = {},
                    label = { Text(if (device.canUseLan) "LAN Direct" else "Cloud") }
                )
                AssistChip(
                    onClick = {},
                    label = {
                        // Seen on the LAN right now beats any cloud signal; otherwise the latest ping decides.
                        val online = device.lanEndpoint != null || (presence?.online ?: device.isOnline())
                        val checking = device.lanEndpoint == null && presence?.checking == true
                        Text((if (online) "Online" else "Offline") + (if (checking) " …" else ""))
                    }
                )
                val wifiLabel = when {
                    !device.ssid.isNullOrBlank() && device.rssi != null -> "${device.ssid} (${device.rssi} dBm)"
                    !device.ssid.isNullOrBlank() -> device.ssid
                    device.rssi != null -> "${device.rssi} dBm"
                    else -> null
                }
                wifiLabel?.let { label ->
                    AssistChip(onClick = {}, label = { Text(label) })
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

            lastToggle?.let { lt ->
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Last toggled ${formatAgo(lt.atSec, nowSec)}" +
                        (lt.by?.let { " by $it" } ?: "") + " via ${lt.via}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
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

            if (canToggle) {
                Button(
                    onClick = onToggle,
                    enabled = !coolingDown && (device.canUseLan || allowCloudActions),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                ) {
                    Text(if (coolingDown) "Cooling down…" else "Toggle Garage Door")
                }
            }

            // Maintenance actions sit behind a disclosure so the toggle stays the one obvious button.
            val showOta = canOtaReboot && (device.canUseLan || allowCloudActions)
            val showReboot = showOta && allowCloudActions
            val showRecheck = allowCloudActions && device.accessLevel.canManageUsers
            if (showOta || showRecheck) {
                var toolsOpen by rememberSaveable(device.id) { mutableStateOf(false) }
                Spacer(modifier = Modifier.height(4.dp))
                TextButton(
                    onClick = { toolsOpen = !toolsOpen },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                ) {
                    Icon(
                        if (toolsOpen) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        contentDescription = null
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        if (firmwareUpdate != null) "Device tools · update available" else "Device tools",
                        color = if (firmwareUpdate != null) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
                AnimatedVisibility(visible = toolsOpen) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (showOta) {
                            OutlinedButton(onClick = onRequestOta) {
                                Text(firmwareUpdate?.let { "Update to v$it" } ?: "Check OTA")
                            }
                        }
                        if (showReboot) {
                            OutlinedButton(onClick = onRequestReboot) { Text("Reboot") }
                        }
                        if (showRecheck) {
                            OutlinedButton(onClick = onRequestLanRecheck) { Text("Re-check LAN Keys") }
                        }
                    }
                }
            }
        }
    }
}

/**
 * The device ID line, replaced for [ToggleActivity.SHOW_MS] by who toggled the door after each new
 * successful toggle. Each event is shown once, and only if it just happened, so opening the app doesn't
 * replay an old toggle. Both texts share one line, so nothing on the card moves.
 */
@Composable
private fun RecentToggleLine(deviceId: String, event: ToggleEvent?, idText: String) {
    val shownKeys = remember(deviceId) { mutableSetOf<String>() }
    var visible by remember(deviceId) { mutableStateOf<ToggleEvent?>(null) }
    // Kept after the event ends so the text stays while fading out.
    var label by remember(deviceId) { mutableStateOf("") }
    LaunchedEffect(deviceId, event?.key) {
        val e = event ?: return@LaunchedEffect
        if (!shownKeys.add(e.key) || !ToggleActivity.isFresh(e)) return@LaunchedEffect
        label = "✓ ${e.label}"
        visible = e
        delay(ToggleActivity.SHOW_MS)
        if (visible?.key == e.key) visible = null
    }
    val statusAlpha by animateFloatAsState(if (visible != null) 1f else 0f, label = "toggleStatusAlpha")
    Box {
        Text(
            text = idText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.alpha(1f - statusAlpha)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .alpha(statusAlpha)
                .then(
                    if (visible == null) {
                        Modifier.clearAndSetSemantics {}
                    } else {
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    }
                )
        )
    }
}

/** "45s ago", "12m ago", "3h ago", "2d ago" (device clock; never negative). */
internal fun formatAgo(atSec: Long, nowSec: Long): String {
    val age = (nowSec - atSec).coerceAtLeast(0L)
    return when {
        age < 60L -> "${age}s ago"
        age < 3_600L -> "${age / 60L}m ago"
        age < 2L * 86_400L -> "${age / 3_600L}h ago"
        else -> "${age / 86_400L}d ago"
    }
}
