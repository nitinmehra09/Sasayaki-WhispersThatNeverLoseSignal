package com.omnimesh.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.omnimesh.app.R

/**
 * Phase 8 accessible onboarding dialog explaining OmniMesh's transports and unaudited notice.
 */
@Composable
public fun OnboardingDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("How Sasayaki delivers messages", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.app_description), style = MaterialTheme.typography.bodyMedium)
                Text(
                    text =
                        "1. Offline-first by default: messages queue locally and hop over Bluetooth LE " +
                            "without accounts, phone numbers, or central servers.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text =
                        "2. Opt-in Internet Mode: off by default. Turning it on switches the entire app red " +
                            "so you always know relays may see your IP address and timing.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text =
                        "3. Pluggable fallback pipes: Sneakernet (.omb files), Animated QR, NFC cards, " +
                            "local Wi-Fi, experimental ultrasonic audio, LoRa/Meshtastic, " +
                            "receive-first public radio, and satellite slow-link profile.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text =
                        "Experimental & Unaudited Notice: until an independent third-party security review " +
                            "completes (Phase 8), do not rely on Sasayaki for high-risk safety scenarios.",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text("Got It")
            }
        },
    )
}
