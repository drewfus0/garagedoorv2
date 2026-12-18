package com.garagedoor.v2.enroll

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddDeviceScreen(onClose: () -> Unit, vm: AddDeviceViewModel = viewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    var confirmLeave by rememberSaveable { mutableStateOf(false) }
    var adopting by rememberSaveable { mutableStateOf(false) }
    if (adopting) {
        AdoptDeviceScreen(onBack = { adopting = false })
        return
    }

    val leave = {
        if (state.accountCreated && state.step != AddDeviceStep.DONE) {
            confirmLeave = true
        } else {
            vm.cancel()
            onClose()
        }
    }
    BackHandler(onBack = leave)

    if (confirmLeave) {
        AlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text("Leave without finishing?") },
            text = {
                Text(
                    "A Firebase account was already created for this device but it is not connected yet. " +
                        "If you leave, delete that account in the Firebase console (Authentication) and " +
                        "start again."
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmLeave = false; vm.cancel(); onClose() }) { Text("Leave") }
            },
            dismissButton = { TextButton(onClick = { confirmLeave = false }) { Text("Stay") } }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(state.deviceId?.let { "Add device $it" } ?: "Add device") },
                navigationIcon = {
                    IconButton(onClick = leave) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            StepHeader(state.step)
            if (state.busy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            state.progress?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            state.error?.let { ErrorCard(it) }

            when (state.step) {
                AddDeviceStep.CONNECT -> {
                    ConnectStep(state, vm::connectToSetupNetwork)
                    OutlinedButton(
                        onClick = { adopting = true },
                        enabled = !state.busy,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Or: adopt a device set up from its own page") }
                }
                AddDeviceStep.WIFI -> WifiStep(state, vm::saveHomeWifi)
                AddDeviceStep.FIND_ON_LAN -> FindStep(state, vm::retryFindOnLan, vm::useManualHost)
                AddDeviceStep.ENROLL -> EnrollStep(state, vm::enroll)
                AddDeviceStep.DONE -> DoneStep(state) { vm.cancel(); onClose() }
            }
        }
    }
}

@Composable
private fun StepHeader(step: AddDeviceStep) {
    val labels = listOf("Connect", "WiFi", "Find", "Enroll")
    val index = step.ordinal.coerceAtMost(labels.size)
    Text(
        labels.mapIndexed { i, label ->
            when {
                i < index -> "✓ $label"
                i == index -> "● $label"
                else -> label
            }
        }.joinToString("   "),
        style = MaterialTheme.typography.labelLarge
    )
}

@Composable
private fun ErrorCard(message: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
    ) {
        Text(
            message,
            modifier = Modifier.padding(12.dp),
            color = MaterialTheme.colorScheme.onErrorContainer
        )
    }
}

@Composable
private fun ConnectStep(state: AddDeviceUiState, onConnect: (String) -> Unit) {
    var password by rememberSaveable { mutableStateOf("") }
    Text(
        "Power the new controller. With no WiFi saved it starts its setup network " +
            "GarageDoor-<device id>. Enter the setup password from its sticker " +
            "(printed by scripts/flash-device.sh)."
    )
    if (!state.usesSystemDialog) {
        Text(
            "On this Android version, first join the GarageDoor network in WiFi settings, then come back.",
            style = MaterialTheme.typography.bodySmall
        )
    }
    OutlinedTextField(
        value = password,
        onValueChange = { password = it.trim() },
        label = { Text("Setup WiFi password") },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrect = false),
        supportingText = { Text("${password.length} characters (16 expected)") },
        modifier = Modifier.fillMaxWidth()
    )
    Button(
        onClick = { onConnect(password) },
        enabled = !state.busy && (password.length >= 8 || !state.usesSystemDialog),
        modifier = Modifier.fillMaxWidth()
    ) { Text("Connect to device") }
}

@Composable
private fun WifiStep(state: AddDeviceUiState, onSave: (String, String) -> Unit) {
    var ssid by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var showPassword by rememberSaveable { mutableStateOf(false) }
    Text("Connected to device ${state.deviceId} (firmware ${state.firmwareVersion}). Which WiFi should it use?")
    if (state.scannedNetworks.isNotEmpty()) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(8.dp)) {
                state.scannedNetworks.take(8).forEach { net ->
                    Text(
                        "${net.ssid}  (${net.rssi} dBm, ${net.encryption})",
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { ssid = net.ssid }
                            .padding(8.dp),
                        style = if (net.ssid == ssid) {
                            MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.primary)
                        } else {
                            MaterialTheme.typography.bodyLarge
                        }
                    )
                }
            }
        }
    }
    OutlinedTextField(
        value = ssid,
        onValueChange = { ssid = it },
        label = { Text("WiFi name (SSID)") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    OutlinedTextField(
        value = password,
        onValueChange = { password = it },
        label = { Text("WiFi password") },
        singleLine = true,
        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrect = false),
        trailingIcon = {
            TextButton(onClick = { showPassword = !showPassword }) { Text(if (showPassword) "Hide" else "Show") }
        },
        modifier = Modifier.fillMaxWidth()
    )
    Text(
        "The device checks the 2.4 GHz band only. After saving, this phone leaves the setup network.",
        style = MaterialTheme.typography.bodySmall
    )
    Button(
        onClick = { onSave(ssid, password) },
        enabled = !state.busy && ssid.isNotBlank(),
        modifier = Modifier.fillMaxWidth()
    ) { Text("Save WiFi on device") }
}

@Composable
private fun FindStep(state: AddDeviceUiState, onRetry: () -> Unit, onManualHost: (String) -> Unit) {
    var host by rememberSaveable { mutableStateOf("") }
    Text(
        "Make sure this phone is back on ${state.homeSsid ?: "your home WiFi"}. " +
            "The device advertises itself as garage-${state.deviceId}.local."
    )
    if (!state.busy) {
        OutlinedButton(onClick = onRetry, modifier = Modifier.fillMaxWidth()) { Text("Search again") }
        OutlinedTextField(
            value = host,
            onValueChange = { host = it.trim() },
            label = { Text("Or enter its IP address (from your router)") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrect = false),
            modifier = Modifier.fillMaxWidth()
        )
        Button(
            onClick = { onManualHost(host) },
            enabled = host.isNotBlank(),
            modifier = Modifier.fillMaxWidth()
        ) { Text("Use this IP") }
    }
}

@Composable
private fun EnrollStep(state: AddDeviceUiState, onEnroll: (String) -> Unit) {
    var name by rememberSaveable { mutableStateOf("Garage Door") }
    Text("Found device ${state.deviceId} at ${state.lanHost}. Name it and connect it to the cloud.")
    OutlinedTextField(
        value = name,
        onValueChange = { name = it.take(64) },
        label = { Text("Device name") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    Text(
        "This creates a Firebase login for the device, authorizes it for device ${state.deviceId}, and " +
            "sends it to the device over your WiFi. The password is generated and never shown.",
        style = MaterialTheme.typography.bodySmall
    )
    Button(
        onClick = { onEnroll(name) },
        enabled = !state.busy && name.isNotBlank(),
        modifier = Modifier.fillMaxWidth()
    ) { Text(if (state.accountCreated) "Retry enrollment" else "Enroll device") }
}

@Composable
private fun DoneStep(state: AddDeviceUiState, onDone: () -> Unit) {
    Text(
        "Device ${state.deviceId} is connected to Firebase and appears on the dashboard. " +
            "Grant family members access to it under Manage Users.",
        style = MaterialTheme.typography.bodyLarge
    )
    Button(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text("Done") }
}
