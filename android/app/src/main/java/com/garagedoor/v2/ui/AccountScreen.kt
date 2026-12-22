package com.garagedoor.v2.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Group
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.garagedoor.v2.BuildConfig
import com.garagedoor.v2.data.DeviceAccessLevel
import com.garagedoor.v2.data.SelfAccessState
import com.garagedoor.v2.update.FirmwareVersions

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AccountScreen(
    state: GarageUiState,
    onOpenUsers: () -> Unit,
    onOpenAddDevice: () -> Unit,
    onRequestDoorAccess: (String, String, String?, DeviceAccessLevel?) -> Unit,
    onCancelOwnRequest: () -> Unit,
    onSignOut: () -> Unit,
    onDismissStatus: () -> Unit,
    modifier: Modifier = Modifier
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    var showRequestDoorDialog by remember { mutableStateOf(false) }

    LaunchedEffect(state.statusMessage) {
        val msg = state.statusMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            onDismissStatus()
        }
    }

    val allowedAccess = (state.selfAccess as? SelfAccessState.Allowed)?.access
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
        modifier = modifier,
        topBar = {
            TopAppBar(title = { Text("Account") })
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
            // Current user profile card
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val displayName = allowedAccess?.displayName?.takeIf { it.isNotBlank() }
                        ?: state.user?.displayName?.takeIf { it.isNotBlank() }
                        ?: state.user?.email
                        ?: allowedAccess?.uid
                        ?: "Signed in"
                    val email = state.user?.email ?: allowedAccess?.email.orEmpty()
                    val uid = state.user?.uid ?: allowedAccess?.uid.orEmpty()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(text = displayName, style = MaterialTheme.typography.titleLarge)
                            if (email.isNotBlank()) {
                                Text(
                                    text = email,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        if (allowedAccess != null) {
                            AssistChip(
                                onClick = {},
                                label = { Text(if (allowedAccess.isAdmin) "Global Admin" else "Member") }
                            )
                        }
                    }

                    if (uid.isNotBlank()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "User ID",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = uid,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            TextButton(
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("Firebase UID", uid))
                                }
                            ) {
                                Icon(Icons.Filled.ContentCopy, contentDescription = "Copy UID")
                                Spacer(modifier = Modifier.padding(horizontal = 4.dp))
                                Text("Copy")
                            }
                        }
                    }

                    if (allowedAccess != null) {
                        val summary = if (allowedAccess.isAdmin) {
                            "Full access to all garage doors, settings, and user management."
                        } else if (allowedAccess.devices.isEmpty()) {
                            "No doors assigned yet."
                        } else {
                            val labels = allowedAccess.devices.entries.map { (id, level) ->
                                val devName = state.devices.firstOrNull { it.id == id }?.name ?: id
                                "$devName (${level.label})"
                            }
                            "Door access: ${labels.joinToString(", ")}."
                        }
                        Text(
                            text = summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    val ownReq = state.ownPendingRequest
                    if (canRequestDoor && ownReq != null) {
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
                                    .padding(12.dp),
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

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (canRequestDoor) {
                            OutlinedButton(onClick = { showRequestDoorDialog = true }) {
                                Text("Request Door Access")
                            }
                        }
                        OutlinedButton(onClick = onSignOut) {
                            Text("Sign out")
                        }
                    }
                }
            }

            // Admin & Device Manager tools
            if (canManageUsers || canAddDevice) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("Management", style = MaterialTheme.typography.titleMedium)
                        if (canManageUsers) {
                            Button(
                                onClick = onOpenUsers,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Filled.Group, contentDescription = null)
                                Spacer(modifier = Modifier.padding(horizontal = 6.dp))
                                Text("User Management")
                                if (state.accessRequests.isNotEmpty()) {
                                    Spacer(modifier = Modifier.padding(horizontal = 6.dp))
                                    Badge { Text("${state.accessRequests.size}") }
                                }
                            }
                        }
                        if (canAddDevice) {
                            OutlinedButton(
                                onClick = onOpenAddDevice,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Filled.AddCircle, contentDescription = null)
                                Spacer(modifier = Modifier.padding(horizontal = 6.dp))
                                Text("Add / Adopt Device")
                            }
                        }
                    }
                }
            }

            // App info & Play Store update check card
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val appCfg = state.androidAppConfig
                    val updateAvailable = when {
                        appCfg?.versionCode != null -> appCfg.versionCode > BuildConfig.VERSION_CODE
                        !appCfg?.versionName.isNullOrBlank() ->
                            FirmwareVersions.availableUpdate(BuildConfig.VERSION_NAME, appCfg?.versionName) != null
                        else -> false
                    }
                    val hasRemoteVersion = appCfg?.versionCode != null || !appCfg?.versionName.isNullOrBlank()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("RainbowGarage v2", style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = "Installed: v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (hasRemoteVersion) {
                            StatusPill(
                                label = if (updateAvailable) "Update Available" else "Up to Date",
                                active = !updateAvailable,
                                activeBg = StatusPalette.closedBg(),
                                activeFg = StatusPalette.closedFg()
                            )
                        }
                    }

                    if (updateAvailable && appCfg != null) {
                        val latestLabel = appCfg.versionName?.let { "v$it" }
                            ?: appCfg.versionCode?.let { "build $it" }
                            ?: "newer version"
                        Text(
                            text = "Latest version: $latestLabel" +
                                (appCfg.versionCode?.let { " ($it)" } ?: ""),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        appCfg.notes?.let { notes ->
                            Text(
                                text = notes,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        appCfg.playStoreUrl?.let { url ->
                            Button(
                                onClick = {
                                    runCatching {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Update on Google Play")
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}
