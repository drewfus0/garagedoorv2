package com.garagedoor.v2.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.garagedoor.v2.data.DevicePresence
import com.garagedoor.v2.data.DoorState
import com.garagedoor.v2.data.GarageDevice
import com.garagedoor.v2.data.ToggleActivity
import com.garagedoor.v2.data.ToggleEvent
import com.garagedoor.v2.update.FirmwareVersions
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    state: GarageUiState,
    onToggle: (GarageDevice) -> Unit,
    onOpenConfig: (String) -> Unit,
    onRecoverLanReboot: (GarageDevice) -> Unit = {},
    onSignIn: () -> Unit,
    onDismissStatus: () -> Unit,
    onPresenceTick: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val snackbarHostState = remember { SnackbarHostState() }
    var pendingRebootDevice by remember { mutableStateOf<GarageDevice?>(null) }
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

    val userNames = remember(state.allUsers) {
        state.allUsers.associate { u -> u.uid to u.displayName.ifBlank { u.email }.ifBlank { "another user" } }
    }

    pendingRebootDevice?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingRebootDevice = null },
            title = { Text("Reboot ${target.name} over WiFi?") },
            text = {
                Text(
                    "${target.name} is offline in the cloud but reachable on your local WiFi. " +
                        "Rebooting restarts the controller cleanly with the garage relay de-energized."
                )
            },
            confirmButton = {
                Button(onClick = {
                    pendingRebootDevice = null
                    onRecoverLanReboot(target)
                }) {
                    Text("Reboot")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRebootDevice = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {
                    Text(if (state.offlineLanMode) "Doors (LAN)" else "Doors")
                },
                actions = {
                    if (state.offlineLanMode) {
                        TextButton(onClick = onSignIn) {
                            Text("Sign in")
                        }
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
                        onOpenConfig = { onOpenConfig(device.id) },
                        onRequestLanReboot = { pendingRebootDevice = device }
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
    onOpenConfig: () -> Unit,
    onRequestLanReboot: () -> Unit
) {
    val canToggle = offlineLanMode || device.accessLevel.canToggle
    val cloudOnline = !offlineLanMode && device.inCloud && (presence?.online ?: device.isOnline(nowSec))
    val cloudChecking = !offlineLanMode && device.inCloud && presence?.checking == true
    val localOnline = device.canUseLan
    val isOffline = !cloudOnline && !localOnline

    val accent = if (isOffline) MaterialTheme.colorScheme.outlineVariant else device.ui.color.accentColor()
    val iconContainer = if (isOffline) MaterialTheme.colorScheme.surfaceVariant else device.ui.color.containerColor()
    val iconTint = if (isOffline) MaterialTheme.colorScheme.onSurfaceVariant else accent

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Row(modifier = Modifier.height(IntrinsicSize.Min)) {
            // Left color accent stripe
            Box(
                modifier = Modifier
                    .width(5.dp)
                    .fillMaxHeight()
                    .background(accent)
            )

            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(16.dp)
            ) {
                // Header: colored door icon badge + Name + Settings gear
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(iconContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                painter = painterResource(device.ui.icon.drawableRes()),
                                contentDescription = null,
                                tint = iconTint,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = device.name,
                                style = MaterialTheme.typography.titleLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            RecentToggleLine(
                                deviceId = device.id,
                                event = recentToggle,
                                idText = "ID: ${device.id}"
                            )
                        }
                    }

                    IconButton(onClick = onOpenConfig) {
                        Box {
                            Icon(
                                Icons.Filled.Settings,
                                contentDescription = "Settings for ${device.name}",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (firmwareUpdate != null) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .align(Alignment.TopEnd)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.primary)
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Unified Door State banner (greyed out when offline so stale readings aren't mistaken for live)
                val (bannerBg, bannerFg, doorLabel) = if (isOffline) {
                    val stateWord = when (device.doorState) {
                        DoorState.CLOSED -> "CLOSED"
                        DoorState.OPEN -> "OPEN"
                        DoorState.UNKNOWN -> "UNKNOWN"
                    }
                    Triple(
                        MaterialTheme.colorScheme.surfaceVariant,
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                        "$stateWord • Offline"
                    )
                } else {
                    when (device.doorState) {
                        DoorState.CLOSED -> Triple(StatusPalette.closedBg(), StatusPalette.closedFg(), "CLOSED • Secured")
                        DoorState.OPEN -> Triple(StatusPalette.openBg(), StatusPalette.openFg(), "OPEN • Door Open")
                        DoorState.UNKNOWN -> Triple(
                            MaterialTheme.colorScheme.surfaceVariant,
                            MaterialTheme.colorScheme.onSurfaceVariant,
                            "UNKNOWN"
                        )
                    }
                }

                Surface(
                    color = bannerBg,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = doorLabel,
                        color = bannerFg,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Separate Cloud and Local status pills (colored when active, dull grey when inactive) + Last seen
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    StatusPill(
                        label = (if (cloudOnline) "Cloud" else "Cloud") + (if (cloudChecking) " …" else ""),
                        active = cloudOnline,
                        activeBg = StatusPalette.closedBg(),
                        activeFg = StatusPalette.closedFg()
                    )
                    StatusPill(
                        label = "Local",
                        active = localOnline,
                        activeBg = StatusPalette.localBg(),
                        activeFg = StatusPalette.localFg()
                    )
                    val lastSeenText = device.updatedAtSec?.takeIf { it > 0L }?.let {
                        "Seen ${formatAgo(it, nowSec)}"
                    } ?: "Seen Never"
                    Text(
                        text = lastSeenText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .align(Alignment.CenterVertically)
                            .padding(start = 4.dp)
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

                if (canToggle) {
                    Spacer(modifier = Modifier.height(14.dp))
                    Button(
                        onClick = onToggle,
                        enabled = !isOffline && !coolingDown && (device.canUseLan || allowCloudActions),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                    ) {
                        Text(
                            when {
                                isOffline -> "Device Offline"
                                coolingDown -> "Cooling down…"
                                else -> "Toggle Garage Door"
                            }
                        )
                    }
                }

                // Proactive recovery actions for ota_reboot+ users when a door is offline in Cloud.
                if (!offlineLanMode && device.accessLevel.canOtaReboot && !cloudOnline && !cloudChecking) {
                    if (localOnline) {
                        Spacer(modifier = Modifier.height(10.dp))
                        OutlinedButton(
                            onClick = onRequestLanReboot,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Cloud Offline · Reboot over WiFi")
                        }
                    } else if (!device.lanCredential.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        OutlinedButton(
                            onClick = onOpenConfig,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Recover via Setup AP")
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun StatusPill(
    label: String,
    active: Boolean,
    activeBg: Color,
    activeFg: Color
) {
    val bg = if (active) activeBg else MaterialTheme.colorScheme.surfaceVariant
    val fg = if (active) activeFg else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
    Surface(
        color = bg,
        shape = RoundedCornerShape(999.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(fg)
            )
            Text(
                text = label,
                color = fg,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
            )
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
