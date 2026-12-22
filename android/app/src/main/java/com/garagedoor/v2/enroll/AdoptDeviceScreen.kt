package com.garagedoor.v2.enroll

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import java.text.DateFormat
import java.util.Date

/** Admin screen: open an adoption window and approve devices that registered themselves. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdoptDeviceScreen(onBack: () -> Unit, vm: AdoptDeviceViewModel = viewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    BackHandler(onBack = onBack)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Adopt a device") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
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
            Text(
                "Open a window for the 6-character device ID. Then join its setup WiFi " +
                    "(GarageDoor-<id>) from any phone or laptop and save your home WiFi on the page that opens. " +
                    "The device registers itself and shows up below. You can optionally enter the sticker password " +
                    "to cryptographically verify the board."
            )
            if (state.busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            state.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }

            OpenWindowForm(busy = state.busy, onOpen = vm::openWindow)

            for (row in state.rows) {
                AdoptionCard(row, busy = state.busy, onVerify = vm::verify, onApprove = vm::approve, onClose = vm::close)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OpenWindowForm(busy: Boolean, onOpen: (String, String, Int) -> Unit) {
    var deviceId by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var minutes by rememberSaveable { mutableIntStateOf(AdoptDeviceViewModel.DEFAULT_WINDOW_MINUTES) }
    var expanded by remember { mutableStateOf(false) }

    OutlinedTextField(
        value = deviceId,
        onValueChange = { deviceId = it.trim().lowercase().take(6) },
        label = { Text("Device ID") },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrect = false),
        modifier = Modifier.fillMaxWidth()
    )
    OutlinedTextField(
        value = password,
        onValueChange = { password = it.trim().take(16) },
        label = { Text("Setup WiFi password (optional)") },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrect = false),
        supportingText = {
            Text(
                if (password.isEmpty()) "Optional — for proof check (stays on this phone)"
                else "Stays on this phone; ${password.length} of 16 characters"
            )
        },
        modifier = Modifier.fillMaxWidth()
    )
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = AdoptDeviceViewModel.WINDOWS.firstOrNull { it.first == minutes }?.second ?: "$minutes minutes",
            onValueChange = {},
            readOnly = true,
            label = { Text("Window") },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth()
        )
        androidx.compose.material3.DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            for ((m, label) in AdoptDeviceViewModel.WINDOWS) {
                DropdownMenuItem(text = { Text(label) }, onClick = { minutes = m; expanded = false })
            }
        }
    }
    Button(
        onClick = { onOpen(deviceId, password, minutes); password = "" },
        enabled = !busy && deviceId.length == 6 && (password.isEmpty() || password.length == 16),
        modifier = Modifier.fillMaxWidth()
    ) { Text("Open adoption window") }
}

@Composable
private fun AdoptionCard(
    row: AdoptionRow,
    busy: Boolean,
    onVerify: (String, String) -> Unit,
    onApprove: (AdoptionRow, String) -> Unit,
    onClose: (String) -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Device ${row.deviceId}", fontWeight = FontWeight.SemiBold)
            row.invite?.let { inv ->
                val open = inv.expiresAtMs > System.currentTimeMillis()
                val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(inv.expiresAtMs))
                Text(if (open) "Window open until $time" else "Window expired", style = MaterialTheme.typography.bodySmall)
            }
            val pending = row.pending
            if (pending == null) {
                Text("Waiting for the device to register itself.", style = MaterialTheme.typography.bodyMedium)
            } else {
                val where = listOfNotNull(pending.ip?.let { "at $it" }, pending.firmwareVersion?.let { "firmware $it" })
                Text("Registered ${where.joinToString(" · ")}".trim(), style = MaterialTheme.typography.bodyMedium)
                when (row.proof) {
                    ProofState.MISMATCH -> Text(
                        "The proof does NOT match the sticker password. Do not approve; reject it.",
                        color = MaterialTheme.colorScheme.error
                    )
                    ProofState.UNKNOWN, ProofState.VERIFIED -> {
                        if (row.proof == ProofState.VERIFIED) {
                            Text("Sticker password verified.", fontWeight = FontWeight.SemiBold)
                        } else {
                            Text(
                                "Confirm the local IP above before approving, or verify with the sticker password.",
                                style = MaterialTheme.typography.bodySmall
                            )
                            var pw by rememberSaveable(row.deviceId) { mutableStateOf("") }
                            OutlinedTextField(
                                value = pw,
                                onValueChange = { pw = it.trim().take(16) },
                                label = { Text("Optional: sticker password to verify") },
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrect = false),
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedButton(onClick = { onVerify(row.deviceId, pw) }, enabled = pw.length == 16) {
                                Text("Verify")
                            }
                        }
                        var name by rememberSaveable(row.deviceId) { mutableStateOf("") }
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it.take(64) },
                            label = { Text("Door name") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(onClick = { onApprove(row, name) }, enabled = !busy) { Text("Approve") }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { onClose(row.deviceId) }, enabled = !busy) {
                    Text(if (pending != null) "Reject" else "Cancel")
                }
            }
        }
    }
}
