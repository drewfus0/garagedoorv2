package com.garagedoor.v2.ui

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
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.garagedoor.v2.data.AccessRequestRecord
import com.garagedoor.v2.data.DeviceAccessLevel
import com.garagedoor.v2.data.GarageDevice
import com.garagedoor.v2.data.UserAccessRecord
import com.garagedoor.v2.data.UserRole

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UserManagementScreen(
    actor: UserAccessRecord,
    devices: List<GarageDevice>,
    requests: List<AccessRequestRecord>,
    users: List<UserAccessRecord>,
    isBusy: Boolean,
    statusMessage: String?,
    onDismissStatus: () -> Unit,
    onBack: () -> Unit,
    onApproveRequest: (AccessRequestRecord, UserRole, Map<String, DeviceAccessLevel>) -> Unit,
    onDenyRequest: (AccessRequestRecord) -> Unit,
    onUpsertUserByUid: (String, String, String, UserRole, Map<String, DeviceAccessLevel>) -> Unit,
    onUpdateUserRole: (String, UserRole) -> Unit,
    onUpdateUserDeviceLevel: (String, String, DeviceAccessLevel) -> Unit,
    onRemoveUser: (String) -> Unit
) {
    val snackbarHostState = remember { SnackbarHostState() }
    var approvingRequest by remember { mutableStateOf<AccessRequestRecord?>(null) }
    var denyingRequest by remember { mutableStateOf<AccessRequestRecord?>(null) }
    var removingUser by remember { mutableStateOf<UserAccessRecord?>(null) }
    var demotingUser by remember { mutableStateOf<UserAccessRecord?>(null) }
    var showAddByUidDialog by remember { mutableStateOf(false) }

    LaunchedEffect(statusMessage) {
        if (!statusMessage.isNullOrBlank()) {
            snackbarHostState.showSnackbar(statusMessage)
            onDismissStatus()
        }
    }

    val deviceLabels = remember(devices) {
        devices.associate { it.id to it.name }
    }
    val managedDeviceIds = remember(actor, devices) {
        if (actor.isAdmin) {
            devices.map { it.id }.sorted()
        } else {
            actor.devices.filterValues { it.canManageUsers }.keys.sorted()
        }
    }

    val usersById = remember(users) { users.associateBy { it.uid } }

    approvingRequest?.let { req ->
        val existingUser = usersById[req.uid]
        val prefilledGrants = managedDeviceIds.associateWith { id ->
            if (req.requestedDeviceId != null) {
                if (id == req.requestedDeviceId) {
                    req.requestedLevel ?: DeviceAccessLevel.TOGGLE
                } else {
                    existingUser?.devices?.get(id) ?: DeviceAccessLevel.NONE
                }
            } else {
                existingUser?.devices?.get(id) ?: req.requestedLevel ?: DeviceAccessLevel.TOGGLE
            }
        }
        GrantAccessDialog(
            title = "Approve ${req.displayName.ifBlank { req.email.ifBlank { req.uid } }}",
            actor = actor,
            managedDeviceIds = managedDeviceIds,
            deviceLabels = deviceLabels,
            requireUidInput = false,
            initialUid = req.uid,
            initialEmail = req.email,
            initialName = req.displayName,
            initialGrants = prefilledGrants,
            onDismiss = { approvingRequest = null },
            onConfirm = { _, _, _, role, grants ->
                approvingRequest = null
                onApproveRequest(req, role, grants)
            }
        )
    }

    if (showAddByUidDialog) {
        GrantAccessDialog(
            title = "Add or Grant User by UID",
            actor = actor,
            managedDeviceIds = managedDeviceIds,
            deviceLabels = deviceLabels,
            requireUidInput = true,
            initialUid = "",
            initialEmail = "",
            initialName = "",
            initialGrants = managedDeviceIds.associateWith { DeviceAccessLevel.TOGGLE },
            onDismiss = { showAddByUidDialog = false },
            onConfirm = { uid, email, name, role, grants ->
                showAddByUidDialog = false
                onUpsertUserByUid(uid, email, name, role, grants)
            }
        )
    }

    denyingRequest?.let { req ->
        AlertDialog(
            onDismissRequest = { denyingRequest = null },
            title = { Text("Deny access request?") },
            text = { Text("Remove the pending request from ${req.displayName.ifBlank { req.email.ifBlank { req.uid } }}?") },
            confirmButton = {
                Button(onClick = {
                    denyingRequest = null
                    onDenyRequest(req)
                }) {
                    Text("Deny")
                }
            },
            dismissButton = {
                TextButton(onClick = { denyingRequest = null }) { Text("Cancel") }
            }
        )
    }

    removingUser?.let { user ->
        AlertDialog(
            onDismissRequest = { removingUser = null },
            title = { Text("Remove ${user.displayName.ifBlank { user.email.ifBlank { user.uid } }}?") },
            text = { Text("This immediately revokes all Firebase access for this account.") },
            confirmButton = {
                Button(onClick = {
                    removingUser = null
                    onRemoveUser(user.uid)
                }) {
                    Text("Remove")
                }
            },
            dismissButton = {
                TextButton(onClick = { removingUser = null }) { Text("Cancel") }
            }
        )
    }

    demotingUser?.let { user ->
        AlertDialog(
            onDismissRequest = { demotingUser = null },
            title = { Text("Demote ${user.displayName.ifBlank { user.email.ifBlank { user.uid } }}?") },
            text = { Text("This user will lose Global Admin privileges and keep only per-device access levels.") },
            confirmButton = {
                Button(onClick = {
                    demotingUser = null
                    onUpdateUserRole(user.uid, UserRole.MEMBER)
                }) {
                    Text("Demote")
                }
            },
            dismissButton = {
                TextButton(onClick = { demotingUser = null }) { Text("Cancel") }
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("User Management") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = { showAddByUidDialog = true }) {
                        Icon(Icons.Filled.Add, contentDescription = "Add user by UID")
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

            Text(
                text = if (actor.isAdmin) {
                    "Global Admin: manage all users, global roles, and per-device access levels."
                } else {
                    "Device Manager: manage non-admin members for the door(s) you manage."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // Pending Access Requests
            Text("Pending Access Requests (${requests.size})", style = MaterialTheme.typography.titleMedium)
            if (requests.isEmpty()) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "No pending access requests.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            } else {
                for (req in requests) {
                    val isExisting = usersById.containsKey(req.uid)
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = req.displayName.ifBlank { req.email.ifBlank { req.uid } },
                                    style = MaterialTheme.typography.titleMedium,
                                    modifier = Modifier.weight(1f)
                                )
                                AssistChip(
                                    onClick = {},
                                    label = { Text(if (isExisting) "Existing Member" else "New User") }
                                )
                            }
                            if (req.email.isNotBlank()) {
                                Text(req.email, style = MaterialTheme.typography.bodySmall)
                            }
                            if (req.requestedDeviceId != null || req.requestedLevel != null) {
                                val devLabel = req.requestedDeviceId?.let { id ->
                                    "${deviceLabels[id] ?: id} ($id)"
                                } ?: "Any door"
                                val lvlLabel = (req.requestedLevel ?: DeviceAccessLevel.TOGGLE).label
                                Text(
                                    text = "Requested: $devLabel — $lvlLabel",
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                            Text(
                                text = "UID: ${req.uid}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (!req.note.isNullOrBlank()) {
                                Text("Note: ${req.note}", style = MaterialTheme.typography.bodySmall)
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = { approvingRequest = req },
                                    enabled = !isBusy,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Approve")
                                }
                                OutlinedButton(
                                    onClick = { denyingRequest = req },
                                    enabled = !isBusy,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Deny")
                                }
                            }
                        }
                    }
                }
            }

            // Authorized Users
            Text("Authorized Users (${users.size})", style = MaterialTheme.typography.titleMedium)
            for (user in users) {
                val isSelf = user.uid == actor.uid
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                val title = user.displayName.ifBlank { user.email.ifBlank { user.uid } }
                                Text(
                                    text = if (isSelf) "$title (You)" else title,
                                    style = MaterialTheme.typography.titleMedium
                                )
                                if (user.email.isNotBlank()) {
                                    Text(user.email, style = MaterialTheme.typography.bodySmall)
                                }
                                Text(
                                    text = "UID: ${user.uid}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            AssistChip(
                                onClick = {},
                                label = { Text(if (user.isAdmin) "Global Admin" else "Member") }
                            )
                        }

                        if (user.isAdmin) {
                            Text(
                                text = "Full control over all garage doors, OTA/reboot, and user management.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            val userDeviceIds = remember(actor, user, managedDeviceIds) {
                                if (actor.isAdmin) {
                                    (managedDeviceIds + user.devices.keys).distinct().sorted()
                                } else {
                                    managedDeviceIds
                                }
                            }
                            for (deviceId in userDeviceIds) {
                                HorizontalDivider()
                                val currentLevel = user.devices[deviceId] ?: DeviceAccessLevel.NONE
                                val canEditDevice =
                                    (actor.isAdmin || actor.devices[deviceId]?.canManageUsers == true) && !isSelf

                                Text(
                                    text = "${deviceLabels[deviceId] ?: deviceId} ($deviceId)",
                                    style = MaterialTheme.typography.labelLarge
                                )
                                DeviceLevelChips(
                                    selected = currentLevel,
                                    enabled = canEditDevice && !isBusy,
                                    onSelect = { nextLevel ->
                                        if (nextLevel != currentLevel) {
                                            onUpdateUserDeviceLevel(user.uid, deviceId, nextLevel)
                                        }
                                    }
                                )
                            }
                        }

                        if (actor.isAdmin && !isSelf) {
                            HorizontalDivider()
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        if (user.isAdmin) {
                                            demotingUser = user
                                        } else {
                                            onUpdateUserRole(user.uid, UserRole.ADMIN)
                                        }
                                    },
                                    enabled = !isBusy,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(if (user.isAdmin) "Demote" else "Make Admin")
                                }
                                OutlinedButton(
                                    onClick = { removingUser = user },
                                    enabled = !isBusy,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Remove")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DeviceLevelChips(
    selected: DeviceAccessLevel,
    enabled: Boolean,
    onSelect: (DeviceAccessLevel) -> Unit
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        for (level in DeviceAccessLevel.entries) {
            FilterChip(
                selected = selected == level,
                onClick = { onSelect(level) },
                enabled = enabled,
                label = { Text(level.label) }
            )
        }
    }
}

@Composable
private fun GrantAccessDialog(
    title: String,
    actor: UserAccessRecord,
    managedDeviceIds: List<String>,
    deviceLabels: Map<String, String>,
    requireUidInput: Boolean,
    initialUid: String,
    initialEmail: String,
    initialName: String,
    initialGrants: Map<String, DeviceAccessLevel>,
    onDismiss: () -> Unit,
    onConfirm: (String, String, String, UserRole, Map<String, DeviceAccessLevel>) -> Unit
) {
    var uidInput by remember { mutableStateOf(initialUid) }
    var emailInput by remember { mutableStateOf(initialEmail) }
    var nameInput by remember { mutableStateOf(initialName) }
    var isGlobalAdmin by remember { mutableStateOf(false) }
    var grants by remember { mutableStateOf(initialGrants) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (requireUidInput) {
                    OutlinedTextField(
                        value = uidInput,
                        onValueChange = { uidInput = it },
                        label = { Text("Firebase UID *") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = nameInput,
                        onValueChange = { nameInput = it },
                        label = { Text("Display Name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = emailInput,
                        onValueChange = { emailInput = it },
                        label = { Text("Email") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                if (actor.isAdmin) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Global Admin", style = MaterialTheme.typography.bodyMedium)
                        Switch(
                            checked = isGlobalAdmin,
                            onCheckedChange = { isGlobalAdmin = it }
                        )
                    }
                }

                if (!isGlobalAdmin) {
                    for (deviceId in managedDeviceIds) {
                        HorizontalDivider()
                        val level = grants[deviceId] ?: DeviceAccessLevel.NONE
                        Text(
                            text = "${deviceLabels[deviceId] ?: deviceId} ($deviceId)",
                            style = MaterialTheme.typography.labelLarge
                        )
                        DeviceLevelChips(
                            selected = level,
                            enabled = true,
                            onSelect = { grants = grants + (deviceId to it) }
                        )
                    }
                }
            }
        },
        confirmButton = {
            val validUid = !requireUidInput || uidInput.isNotBlank()
            val validGrants = isGlobalAdmin || grants.values.any { it.canView }
            Button(
                onClick = {
                    val role = if (actor.isAdmin && isGlobalAdmin) UserRole.ADMIN else UserRole.MEMBER
                    onConfirm(uidInput.trim(), emailInput.trim(), nameInput.trim(), role, grants)
                },
                enabled = validUid && validGrants
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
