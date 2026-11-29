package com.omnimesh.app.ui.screens

import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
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

@Suppress("LongParameterList")
@Composable
public fun SettingsScreen(
    consent: InternetConsentState,
    onSelectInternetMode: (InternetMode, Long?) -> Unit,
    onUpdateRelays: (List<String>) -> Unit,
    onClearAllChatHistory: () -> Unit = {},
    onOpenOfflineTools: () -> Unit = {},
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
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionHeader("AUTOMATIC ROUTING & INTERNET")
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
            SectionHeader("OFFLINE & RADIO TOOLS")
            OfflineToolsEntryCard(onClick = onOpenOfflineTools)
        }
        item {
            SectionHeader("NOSTR RELAYS")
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
            RelayRowItem(relayUrl = relayUrl, onRemove = { onUpdateRelays(consent.configuredRelays - relayUrl) })
        }
        item {
            SectionHeader("DEVICE & PRIVACY")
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
                                "Rotated key ID -> ${stmt.newKeyId.toHexLower()}"
                            } else {
                                "Key rotation unavailable in preview mode"
                            }
                    }
                },
            )
        }
        item { ClearChatHistoryCard(onRequestClearAll = { showClearAllDialog = true }) }
        item {
            Text(
                text = "Panic Wipe: triple-tap \"OmniMesh\" in the top bar for a cancellable 3-second wipe.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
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
private fun SectionHeader(label: String) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, bottom = 4.dp),
    )
}

@Composable
private fun OfflineToolsEntryCard(onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Air-Gap & Hardware Transports", style = MaterialTheme.typography.titleMedium)
                Text(
                    text = "Animated QR, .omb files, Wi-Fi Direct, Ultrasonic, LoRa, Radio, Satellite",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null)
        }
    }
}

@Composable
private fun RelayRowItem(
    relayUrl: String,
    onRemove: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(relayUrl, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = onRemove) { Text("Remove") }
        }
    }
}

@Composable
private fun InternetModeSettingsCard(
    consent: InternetConsentState,
    autoOffOneHour: Boolean,
    onToggleAutoOff: (Boolean) -> Unit,
    onSelectMode: (InternetMode) -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "Messages always auto-route over nearby Bluetooth & local Wi-Fi.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            InternetModeOptionRow(
                selected = consent.mode == InternetMode.OFF,
                title = "Offline only (default)",
                subtitle = "Zero internet traffic. Nearby Bluetooth & Wi-Fi LAN only.",
                onClick = { onSelectMode(InternetMode.OFF) },
            )
            InternetModeOptionRow(
                selected = consent.mode == InternetMode.OWN_MESSAGES,
                title = "Include Internet (my messages)",
                subtitle = "Also routes over Nostr relays to reach remote contacts.",
                onClick = { onSelectMode(InternetMode.OWN_MESSAGES) },
            )
            InternetModeOptionRow(
                selected = consent.mode == InternetMode.BRIDGE,
                title = "Include Internet + Mesh Bridge",
                subtitle = "Also relays encrypted traffic for nearby offline peers.",
                onClick = { onSelectMode(InternetMode.BRIDGE) },
            )
            OutlinedButton(onClick = { onToggleAutoOff(!autoOffOneHour) }, shape = RoundedCornerShape(10.dp)) {
                Text(if (autoOffOneHour) "Auto-off timer: 1 hour (ON)" else "Auto-off timer: Off")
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
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Column(modifier = Modifier.padding(start = 6.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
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
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Sockets stay closed while Offline only.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = newRelayDraft,
                    onValueChange = onDraftChange,
                    modifier = Modifier.weight(1f),
                    label = { Text("wss://relay.example") },
                    shape = RoundedCornerShape(12.dp),
                    singleLine = true,
                )
                Button(
                    onClick = onAddRelay,
                    enabled = newRelayDraft.isNotBlank(),
                    shape = RoundedCornerShape(12.dp),
                ) { Text("Add") }
            }
            OutlinedButton(onClick = onRestoreDefaults, shape = RoundedCornerShape(10.dp)) {
                Text("Restore Default Relays")
            }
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
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Background Mesh Service", style = MaterialTheme.typography.titleMedium)
            Text(
                text = "Android API ${Build.VERSION.SDK_INT} • Missing permissions: $missingPermissionsCount",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (missingPermissionsCount > 0) {
                    Button(onClick = onGrantPermissions, shape = RoundedCornerShape(10.dp)) {
                        Text("Grant")
                    }
                }
                OutlinedButton(onClick = onStartService, shape = RoundedCornerShape(10.dp)) { Text("Start") }
                OutlinedButton(onClick = onStopService, shape = RoundedCornerShape(10.dp)) { Text("Stop") }
            }
            OutlinedButton(
                onClick = onOpenBleSpike,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("BLE Diagnostics Probe") }
        }
    }
}

@Composable
private fun IdentityKeyRotationCard(
    rotationStatus: String,
    onRotate: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Identity Key Rotation", style = MaterialTheme.typography.titleMedium)
            Text(
                rotationStatus,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = onRotate, shape = RoundedCornerShape(10.dp)) { Text("Rotate Identity Keys") }
        }
    }
}

@Composable
private fun ClearChatHistoryCard(onRequestClearAll: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Chat History", style = MaterialTheme.typography.titleMedium)
            Text(
                text = "Delete all local messages while keeping your identity and contacts.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = onRequestClearAll, shape = RoundedCornerShape(10.dp)) {
                Text("Clear All Chat History")
            }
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

private const val ONE_HOUR_MS: Long = 3_600_000L
