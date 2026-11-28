package com.omnimesh.app.ui.screens

import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimesh.app.OmniMeshServiceLocator
import com.omnimesh.app.service.MeshForegroundService
import com.omnimesh.app.service.OmniMeshPermissions
import com.omnimesh.core.service.InternetConsentState
import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.MessagingServiceContractRules
import kotlinx.coroutines.launch

@Composable
public fun SettingsScreen(
    consent: InternetConsentState,
    onSelectInternetMode: (InternetMode, Long?) -> Unit,
    onUpdateRelays: (List<String>) -> Unit,
    onClearAllChatHistory: () -> Unit = {},
    onOpenBleSpike: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var missingPermissions by remember { mutableStateOf(OmniMeshPermissions.missingMeshPermissions(context)) }
    var newRelayDraft by rememberSaveable { mutableStateOf("") }
    var autoOffOneHour by rememberSaveable { mutableStateOf(false) }
    var rotationStatus by rememberSaveable { mutableStateOf("Retired keys kept for grace-period decryption") }
    var showClearAllDialog by rememberSaveable { mutableStateOf(false) }

    val permissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            missingPermissions = OmniMeshPermissions.missingMeshPermissions(context)
        }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            InternetModeSettingsCard(
                consent = consent,
                autoOffOneHour = autoOffOneHour,
                onToggleAutoOff = { autoOffOneHour = it },
                onSelectMode = { mode ->
                    val duration = if (autoOffOneHour && mode != InternetMode.OFF) ONE_HOUR_MS else null
                    onSelectInternetMode(mode, duration)
                },
            )
        }

        item {
            NostrRelayEditorCard(
                newRelayDraft = newRelayDraft,
                onDraftChange = { newRelayDraft = it },
                onAddRelay = {
                    onUpdateRelays(consent.configuredRelays + newRelayDraft.trim())
                    newRelayDraft = ""
                },
                onRestoreDefaults = { onUpdateRelays(MessagingServiceContractRules.DEFAULT_SEED_NOSTR_RELAYS) },
            )
        }

        items(consent.configuredRelays, key = { it }) { relayUrl ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(relayUrl, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = { onUpdateRelays(consent.configuredRelays - relayUrl) }) {
                        Text("Remove")
                    }
                }
            }
        }

        item {
            HorizontalDivider()
            MeshServiceDiagnosticsCard(
                missingPermissionsCount = missingPermissions.size,
                onGrantPermissions = {
                    val req = OmniMeshPermissions.requiredMeshPermissions(Build.VERSION.SDK_INT)
                    permissionLauncher.launch(req.toTypedArray())
                },
                onStartService = { MeshForegroundService.start(context) },
                onStopService = { MeshForegroundService.stop(context) },
                onOpenBleSpike = onOpenBleSpike,
            )
        }

        item {
            IdentityKeyRotationCard(
                rotationStatus = rotationStatus,
                onRotate = {
                    scope.launch {
                        val stmt = OmniMeshServiceLocator.androidServiceOrNull?.rotateIdentityAndSignStatement()
                        rotationStatus =
                            if (stmt != null) {
                                "Rotated key ID -> ${stmt.newKeyId.toHexLower()} (dual-signed transition)"
                            } else {
                                "Key rotation unavailable in preview mode"
                            }
                    }
                },
            )
        }

        item {
            ClearChatHistoryCard(onRequestClearAll = { showClearAllDialog = true })
        }

        item {
            Text(
                text = "Panic Wipe: triple-tap the \"OmniMesh\" title in the top bar for a cancellable 3s wipe.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    if (showClearAllDialog) {
        ConfirmClearAllHistoryDialog(
            onDismiss = { showClearAllDialog = false },
            onConfirm = {
                showClearAllDialog = false
                onClearAllChatHistory()
            },
        )
    }
}

@Composable
private fun InternetModeSettingsCard(
    consent: InternetConsentState,
    autoOffOneHour: Boolean,
    onToggleAutoOff: (Boolean) -> Unit,
    onSelectMode: (InternetMode) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Global Internet Mode", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            InternetModeOptionRow(
                selected = consent.mode == InternetMode.OFF,
                title = "Offline only (default)",
                subtitle = "Internet sockets closed. Local BLE routes only.",
                onClick = { onSelectMode(InternetMode.OFF) },
            )
            InternetModeOptionRow(
                selected = consent.mode == InternetMode.OWN_MESSAGES,
                title = "Internet: send my messages",
                subtitle = "Sends own messages and receives messages addressed to you.",
                onClick = { onSelectMode(InternetMode.OWN_MESSAGES) },
            )
            InternetModeOptionRow(
                selected = consent.mode == InternetMode.BRIDGE,
                title = "Internet: act as a bridge",
                subtitle = "Also relays other people's encrypted traffic (rate & battery capped).",
                onClick = { onSelectMode(InternetMode.BRIDGE) },
            )
            OutlinedButton(onClick = { onToggleAutoOff(!autoOffOneHour) }) {
                Text(if (autoOffOneHour) "Auto-off timer: 1 hour (ON)" else "Auto-off timer: Disabled")
            }
        }
    }
}

@Composable
private fun InternetModeOptionRow(
    selected: Boolean,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Column(modifier = Modifier.padding(start = 6.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun MeshServiceDiagnosticsCard(
    missingPermissionsCount: Int,
    onGrantPermissions: () -> Unit,
    onStartService: () -> Unit,
    onStopService: () -> Unit,
    onOpenBleSpike: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Android Mesh Service & BLE Diagnostics", style = MaterialTheme.typography.titleMedium)
            Text(
                text = "API ${Build.VERSION.SDK_INT} • Missing permissions: $missingPermissionsCount",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (missingPermissionsCount > 0) {
                    Button(onClick = onGrantPermissions) { Text("Grant Permissions") }
                }
                OutlinedButton(onClick = onStartService) { Text("Start Service") }
                OutlinedButton(onClick = onStopService) { Text("Stop") }
            }
            OutlinedButton(onClick = onOpenBleSpike, modifier = Modifier.fillMaxWidth()) {
                Text("Open BLE Feasibility Spike (B0.1)")
            }
        }
    }
}

@Composable
private fun NostrRelayEditorCard(
    newRelayDraft: String,
    onDraftChange: (String) -> Unit,
    onAddRelay: () -> Unit,
    onRestoreDefaults: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Nostr Relay List (Editable)", style = MaterialTheme.typography.titleMedium)
            Text("Sockets stay closed while Internet Mode is OFF.", style = MaterialTheme.typography.bodySmall)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = newRelayDraft,
                    onValueChange = onDraftChange,
                    modifier = Modifier.weight(1f),
                    label = { Text("wss://relay.example") },
                    singleLine = true,
                )
                Button(onClick = onAddRelay, enabled = newRelayDraft.isNotBlank()) { Text("Add") }
            }
            OutlinedButton(onClick = onRestoreDefaults) { Text("Restore Default Relays") }
        }
    }
}

@Composable
private fun ConfirmClearAllHistoryDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Clear all chat history?") },
        text = { Text("Delete all local messages across every chat? Your identity and contacts stay saved.") },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Clear All") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ClearChatHistoryCard(onRequestClearAll: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Chat History", style = MaterialTheme.typography.titleMedium)
            Text(
                text = "Delete local chat messages while keeping your identity and contacts.",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(onClick = onRequestClearAll) { Text("Clear All Chat History") }
        }
    }
}

@Composable
private fun IdentityKeyRotationCard(
    rotationStatus: String,
    onRotate: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Phase 8 — Identity Key Rotation", style = MaterialTheme.typography.titleMedium)
            Text(rotationStatus, style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = onRotate) { Text("Rotate Identity Keys") }
        }
    }
}

private const val ONE_HOUR_MS: Long = 3_600_000L
