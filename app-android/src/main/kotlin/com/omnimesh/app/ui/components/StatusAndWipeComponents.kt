package com.omnimesh.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimesh.core.service.InternetConsentState
import com.omnimesh.core.service.MeshStatus
import com.omnimesh.core.service.TransportKind
import kotlinx.coroutines.delay

/**
 * Top bar featuring triple-tap panic-wipe gesture on the OmniMesh logo/title (`ui-context.md`).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
public fun OmniMeshTopBar(
    isInternetMode: Boolean,
    title: String = "OmniMesh",
    navigationAction: (@Composable () -> Unit)? = null,
    trailingAction: (@Composable () -> Unit)? = null,
    onTripleTapLogo: () -> Unit,
) {
    var tapCount by remember { mutableIntStateOf(0) }
    var lastTapMs by remember { mutableLongStateOf(0L) }

    val containerColor = if (isInternetMode) Color(0xFFB91C1C) else MaterialTheme.colorScheme.surface
    val contentColor = if (isInternetMode) Color.White else MaterialTheme.colorScheme.onSurface

    TopAppBar(
        title = {
            Text(
                text = title,
                fontWeight = FontWeight.Bold,
                modifier =
                    Modifier.clickable {
                        val now = System.currentTimeMillis()
                        if (now - lastTapMs <= 1_500L) {
                            tapCount += 1
                        } else {
                            tapCount = 1
                        }
                        lastTapMs = now
                        if (tapCount >= 3) {
                            tapCount = 0
                            onTripleTapLogo()
                        }
                    },
            )
        },
        navigationIcon = {
            navigationAction?.invoke()
        },
        actions = {
            trailingAction?.invoke()
        },
        colors =
            TopAppBarDefaults.topAppBarColors(
                containerColor = containerColor,
                titleContentColor = contentColor,
                navigationIconContentColor = contentColor,
                actionIconContentColor = contentColor,
            ),
    )
}

/**
 * Always-visible transport & Internet Mode banner (`ui-context.md` & §7.3b).
 * Communicates state via text, badge label, and color together (never color alone).
 */
@Composable
public fun TransportStatusBanner(
    consent: InternetConsentState,
    meshStatus: MeshStatus,
    missingMeshPermissions: Boolean = false,
    onRequestMeshPermissions: () -> Unit = {},
    onQuickToggleInternet: () -> Unit,
    onDisableInternet: () -> Unit,
) {
    val isInternet = consent.isInternetActive
    val bannerBg = if (isInternet) Color(0xFF991B1B) else MaterialTheme.colorScheme.primaryContainer
    val bannerFg = if (isInternet) Color.White else MaterialTheme.colorScheme.onPrimaryContainer

    val bleDetail = meshStatus.transports.firstOrNull { it.transport == TransportKind.BLE }?.detail
    val relaySuffix =
        if (consent.configuredRelays.isEmpty()) {
            " • no relays (open Settings)"
        } else {
            " • ${meshStatus.connectedRelayCount}/${consent.configuredRelays.size} relays"
        }
    val bannerText =
        when {
            consent.isBridging ->
                "[NET] INTERNET MODE ON • BRIDGING$relaySuffix"
            isInternet ->
                "[NET] INTERNET MODE ON$relaySuffix"
            missingMeshPermissions ->
                "[BLE] Bluetooth permission needed to find nearby phones"
            bleDetail == "RADIO_DISABLED" ->
                "[BLE] Bluetooth is OFF — turn on Bluetooth to connect nearby phones"
            else -> {
                val queuedSuffix =
                    if (meshStatus.queuedOutboundCount > 0) {
                        " • ${meshStatus.queuedOutboundCount} queued"
                    } else {
                        ""
                    }
                "[BLE] Bluetooth mesh: ${meshStatus.blePeerCount} peers$queuedSuffix"
            }
        }

    Surface(color = bannerBg, contentColor = bannerFg, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = bannerText,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (isInternet) FontWeight.Bold else FontWeight.Medium,
                modifier = Modifier.weight(1f).padding(end = 8.dp),
            )
            if (isInternet) {
                Button(
                    onClick = onDisableInternet,
                    colors =
                        ButtonDefaults.buttonColors(
                            containerColor = Color.White,
                            contentColor = Color(0xFF991B1B),
                        ),
                ) {
                    Text("Turn off")
                }
            } else if (missingMeshPermissions) {
                Button(onClick = onRequestMeshPermissions) {
                    Text("Allow BLE")
                }
            } else {
                OutlinedButton(onClick = onQuickToggleInternet) {
                    Text("Internet: OFF")
                }
            }
        }
    }
}

/**
 * Cancellable 3-second panic-wipe countdown triggered after triple-tapping the app logo.
 */
@Composable
public fun PanicWipeCountdownDialog(
    onCancel: () -> Unit,
    onCountdownFinished: () -> Unit,
) {
    var remainingSeconds by remember { mutableIntStateOf(3) }

    LaunchedEffect(Unit) {
        while (remainingSeconds > 0) {
            delay(1_000L)
            remainingSeconds -= 1
        }
        onCountdownFinished()
    }

    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Wiping... tap to cancel", color = Color(0xFFB91C1C), fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Deleting hardware wrapping keys and wiping all local data in $remainingSeconds s.")
                Text(
                    text = "Tap Cancel now to keep your identity and messages.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onCancel,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
            ) {
                Text("Cancel Wipe ($remainingSeconds)")
            }
        },
    )
}

@Composable
public fun InternetFirstUseDisclosureDialog(
    onAccept: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Enable Internet Mode?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "What you gain: your messages can travel across cities or countries through Nostr relays.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text =
                        "What you expose: relays and network observers can see your IP address, timing, " +
                            "and which relay you contact. Message content remains end-to-end encrypted.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text =
                        "While Internet Mode is on, the entire app turns red. You can turn it off in one tap " +
                            "at any time.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onAccept,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB91C1C), contentColor = Color.White),
            ) {
                Text("Turn On Internet Mode")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Stay Offline")
            }
        },
    )
}

@Composable
public fun BridgeOptInDisclosureDialog(
    onAccept: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Act as an Internet Bridge?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text =
                        "Bridge mode carries other people's encrypted messages onto and off the internet " +
                            "to extend the offline mesh.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text =
                        "Trade-offs: exposes your IP address to relays and uses your mobile data and battery " +
                            "(rate-capped and paused below 20% battery when unplugged).",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onAccept,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB91C1C), contentColor = Color.White),
            ) {
                Text("Enable Bridge Mode")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Composable
public fun WipedStateScreen(onStartFresh: () -> Unit) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.background)
                .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Device Wiped", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text(
            text =
                "Hardware wrapping keys, identity keys, contacts, and message history have been destroyed. " +
                    "Internet Mode is OFF.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Button(onClick = onStartFresh, modifier = Modifier.fillMaxWidth()) {
            Text("Start Fresh with New Identity")
        }
    }
}
