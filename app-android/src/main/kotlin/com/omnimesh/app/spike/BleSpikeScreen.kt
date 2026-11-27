package com.omnimesh.app.spike

import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
public fun BleSpikeScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val controller = remember(context) { BleSpikeController(context) }
    val state by controller.state.collectAsStateWithLifecycle()

    val permissionLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestMultiplePermissions(),
        ) {
            controller.refreshCapabilities()
        }

    LaunchedEffect(controller) {
        controller.refreshCapabilities()
    }

    DisposableEffect(controller) {
        onDispose {
            controller.release()
        }
    }

    Scaffold { innerPadding ->
        LazyColumn(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                BleSpikeHeaderRow(onBack = onBack)
            }

            item {
                BleSpikeDeviceSummaryCard(state = state)
            }

            item {
                BleSpikeControlsRow(
                    state = state,
                    onRequestPermissions = {
                        val required = BleSpikeConfig.requiredPermissionsForApi(Build.VERSION.SDK_INT)
                        permissionLauncher.launch(required.toTypedArray())
                    },
                    onToggleForegroundService = {
                        if (state.isForegroundServiceActive) {
                            controller.stopForegroundSpikeService()
                        } else {
                            controller.startForegroundSpikeService()
                        }
                    },
                    onToggleAdvertising = {
                        if (state.isAdvertising) {
                            controller.stopPeripheralAndAdvertise()
                        } else {
                            controller.startPeripheralAndAdvertise()
                        }
                    },
                    onToggleScanning = {
                        if (state.isScanning) {
                            controller.stopScan()
                        } else {
                            controller.startFilteredScan()
                        }
                    },
                )
            }

            val connectedAddress = state.connectedPeerAddress
            if (connectedAddress != null) {
                item {
                    BleSpikeConnectedPeerCard(
                        connectedAddress = connectedAddress,
                        onSendPing = controller::sendRawPing,
                        onDisconnect = controller::disconnectPeer,
                    )
                }
            }

            item {
                Text(
                    text = "Discovered Peers (${state.peers.size})",
                    style = MaterialTheme.typography.titleMedium,
                )
            }

            items(state.peers, key = { it.address }) { peer ->
                BleSpikePeerRow(
                    peer = peer,
                    onConnect = { controller.connectToPeer(peer.address) },
                )
            }

            item {
                Spacer(modifier = Modifier.height(4.dp))
                HorizontalDivider()
                Text(
                    text = "Spike Log",
                    style = MaterialTheme.typography.titleMedium,
                )
            }

            items(state.logs) { entry ->
                Text(text = entry, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun BleSpikeHeaderRow(onBack: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = "BLE Feasibility Spike (B0.1)",
            style = MaterialTheme.typography.titleLarge,
        )
        OutlinedButton(onClick = onBack) {
            Text("Back")
        }
    }
}

@Composable
private fun BleSpikeDeviceSummaryCard(state: BleSpikeUiState) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("Device: ${state.deviceModel}", style = MaterialTheme.typography.bodyMedium)
            Text("OS: ${state.androidVersion}", style = MaterialTheme.typography.bodyMedium)
            Text(
                text =
                    "BT On: ${state.bluetoothEnabled} | Multi-Adv: ${state.multipleAdvSupported} " +
                        "| Ext-Adv: ${state.extendedAdvSupported}",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text =
                    "Permissions: ${if (state.permissionsGranted) "Granted" else "Missing"} | " +
                        "MTU: ${state.negotiatedMtu} (usable ${state.negotiatedMtu - 3}B)",
                style = MaterialTheme.typography.bodySmall,
            )
            if (state.ephemeralIdHex.isNotEmpty()) {
                Text(
                    text = "Ephemeral Adv ID: ${state.ephemeralIdHex}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BleSpikeControlsRow(
    state: BleSpikeUiState,
    onRequestPermissions: () -> Unit,
    onToggleForegroundService: () -> Unit,
    onToggleAdvertising: () -> Unit,
    onToggleScanning: () -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Button(onClick = onRequestPermissions) {
            Text("Request Permissions")
        }
        Button(onClick = onToggleForegroundService) {
            Text(if (state.isForegroundServiceActive) "Stop FGS" else "Start FGS")
        }
        Button(onClick = onToggleAdvertising) {
            Text(if (state.isAdvertising) "Stop Adv/Server" else "Start Adv/Server")
        }
        Button(onClick = onToggleScanning) {
            Text(if (state.isScanning) "Stop Scan" else "Start Filtered Scan")
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BleSpikeConnectedPeerCard(
    connectedAddress: String,
    onSendPing: (Int) -> Unit,
    onDisconnect: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Connected: $connectedAddress",
                style = MaterialTheme.typography.titleSmall,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BleSpikeConfig.TEST_PAYLOAD_SIZES.forEach { size ->
                    Button(onClick = { onSendPing(size) }) {
                        Text("Ping ${size}B")
                    }
                }
                OutlinedButton(onClick = onDisconnect) {
                    Text("Disconnect")
                }
            }
        }
    }
}

@Composable
private fun BleSpikePeerRow(
    peer: DiscoveredSpikePeer,
    onConnect: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(peer.name, style = MaterialTheme.typography.titleSmall)
                Text(
                    text = "${peer.address} | RSSI ${peer.rssi} dBm",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (peer.ephemeralIdHex.isNotEmpty()) {
                    Text(
                        text = "Ephemeral ID: ${peer.ephemeralIdHex}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            Button(onClick = onConnect) {
                Text("Connect")
            }
        }
    }
}
