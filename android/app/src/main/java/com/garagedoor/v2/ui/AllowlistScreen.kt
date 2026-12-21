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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.garagedoor.v2.data.AccessRequestRecord
import com.garagedoor.v2.data.DeviceAccessLevel
import com.garagedoor.v2.data.DeviceDirectoryEntry

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AllowlistScreen(
    uid: String,
    email: String?,
    defaultDisplayName: String?,
    deviceDirectory: List<DeviceDirectoryEntry>,
    pendingRequest: AccessRequestRecord?,
    isBusy: Boolean,
    statusMessage: String?,
    onDismissStatus: () -> Unit,
    onSubmitRequest: (String, String, String?, DeviceAccessLevel?) -> Unit,
    onCancelRequest: () -> Unit,
    onRetry: () -> Unit,
    onSignOut: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    val snackbarHostState = remember { SnackbarHostState() }
    var displayNameInput by rememberSaveable(uid) {
        mutableStateOf(defaultDisplayName?.takeIf { it.isNotBlank() } ?: email.orEmpty())
    }
    var selectedDeviceId by rememberSaveable(uid) { mutableStateOf<String?>(null) }
    var selectedLevel by remember { mutableStateOf(DeviceAccessLevel.TOGGLE) }
    var noteInput by rememberSaveable(uid) { mutableStateOf("") }

    LaunchedEffect(statusMessage) {
        if (!statusMessage.isNullOrBlank()) {
            snackbarHostState.showSnackbar(statusMessage)
            onDismissStatus()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(24.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.Center
        ) {
            if (isBusy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Spacer(modifier = Modifier.height(12.dp))
            }

            Text(
                text = "Ask for access",
                style = MaterialTheme.typography.headlineSmall
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Signed in as ${email ?: uid}, but this account can't open any garage doors yet. Send a request and an admin will approve it.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(16.dp))

            if (pendingRequest != null) {
                val targetName = pendingRequest.requestedDeviceId?.let { reqId ->
                    deviceDirectory.firstOrNull { it.id == reqId }?.name ?: reqId
                } ?: "Any door"
                val levelLabel = (pendingRequest.requestedLevel ?: DeviceAccessLevel.TOGGLE).label
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Access Request Pending",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        Text(
                            text = "Requested: $targetName ($levelLabel)",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        if (!pendingRequest.note.isNullOrBlank()) {
                            Text(
                                text = "Note: ${pendingRequest.note}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        OutlinedButton(
                            onClick = onCancelRequest,
                            enabled = !isBusy
                        ) {
                            Text("Cancel Request")
                        }
                    }
                }
            } else {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "Your request",
                            style = MaterialTheme.typography.titleMedium
                        )
                        OutlinedTextField(
                            value = displayNameInput,
                            onValueChange = { displayNameInput = it },
                            label = { Text("Your Name") },
                            singleLine = true,
                            enabled = !isBusy,
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (deviceDirectory.isNotEmpty()) {
                            Text("Garage Door", style = MaterialTheme.typography.labelLarge)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                FilterChip(
                                    selected = selectedDeviceId == null,
                                    onClick = { selectedDeviceId = null },
                                    enabled = !isBusy,
                                    label = { Text("Any door") }
                                )
                                for (entry in deviceDirectory) {
                                    FilterChip(
                                        selected = selectedDeviceId == entry.id,
                                        onClick = { selectedDeviceId = entry.id },
                                        enabled = !isBusy,
                                        label = { Text(entry.name) }
                                    )
                                }
                            }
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
                                    enabled = !isBusy,
                                    label = { Text(level.label) }
                                )
                            }
                        }
                        OutlinedTextField(
                            value = noteInput,
                            onValueChange = { noteInput = it },
                            label = { Text("Note for Admin (optional)") },
                            singleLine = true,
                            enabled = !isBusy,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            onClick = {
                                onSubmitRequest(displayNameInput, noteInput, selectedDeviceId, selectedLevel)
                            },
                            enabled = !isBusy && displayNameInput.isNotBlank(),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Send Request")
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Your user ID (an admin can add you with it)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = uid,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(
                    onClick = { clipboard.setText(AnnotatedString(uid)) },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Copy UID")
                }
                Button(
                    onClick = onRetry,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Check Access")
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            TextButton(onClick = onSignOut) {
                Text("Sign out")
            }
        }
    }
}
