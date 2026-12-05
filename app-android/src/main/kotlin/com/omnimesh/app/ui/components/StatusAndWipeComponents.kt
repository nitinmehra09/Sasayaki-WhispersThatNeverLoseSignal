package com.omnimesh.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.omnimesh.app.R
import com.omnimesh.core.service.InternetConsentState
import com.omnimesh.core.service.MeshStatus
import com.omnimesh.core.service.TransportKind
import kotlinx.coroutines.delay

/**
 * Clean top bar featuring triple-tap panic-wipe gesture on the OmniMesh logo/title (`ui-context.md`).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
public fun OmniMeshTopBar(
    isInternetMode: Boolean,
    title: String = stringResource(R.string.app_name),
    subtitle: String? = null,
    navigationAction: (@Composable () -> Unit)? = null,
    trailingAction: (@Composable () -> Unit)? = null,
    onTripleTapLogo: () -> Unit,
) {
    var tapCount by remember { mutableIntStateOf(0) }
    var lastTapMs by remember { mutableLongStateOf(0L) }

    val containerColor = if (isInternetMode) Color(0xFFB91C1C) else MaterialTheme.colorScheme.surface
    val contentColor = if (isInternetMode) Color.White else MaterialTheme.colorScheme.onSurface

    Column {
        TopAppBar(
            title = {
                Row(
                    modifier =
                        Modifier.clickable {
                            val now = System.currentTimeMillis()
                            tapCount = if (now - lastTapMs <= 1_500L) tapCount + 1 else 1
                            lastTapMs = now
                            if (tapCount >= 3) {
                                tapCount = 0
                                onTripleTapLogo()
                            }
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (navigationAction == null) {
                        OmniMeshMark(tint = if (isInternetMode) contentColor else MaterialTheme.colorScheme.primary)
                    }
                    Column {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!subtitle.isNullOrBlank()) {
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = contentColor.copy(alpha = 0.8f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            },
            navigationIcon = { navigationAction?.invoke() },
            actions = { trailingAction?.invoke() },
            colors =
                TopAppBarDefaults.topAppBarColors(
                    containerColor = containerColor,
                    titleContentColor = contentColor,
                    navigationIconContentColor = contentColor,
                    actionIconContentColor = contentColor,
                ),
        )
        if (!isInternetMode) {
            HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
private fun OmniMeshMark(tint: Color) {
    Canvas(Modifier.size(28.dp)) {
        val top = Offset(size.width * 0.5f, size.height * 0.22f)
        val left = Offset(size.width * 0.2f, size.height * 0.72f)
        val right = Offset(size.width * 0.8f, size.height * 0.72f)
        val center = Offset(size.width * 0.5f, size.height * 0.52f)
        val stroke = 1.5.dp.toPx()
        drawLine(tint, top, left, stroke, StrokeCap.Round)
        drawLine(tint, top, right, stroke, StrokeCap.Round)
        drawLine(tint, left, right, stroke, StrokeCap.Round)
        drawLine(tint, top, center, stroke, StrokeCap.Round)
        drawLine(tint, left, center, stroke, StrokeCap.Round)
        drawLine(tint, right, center, stroke, StrokeCap.Round)
        for (point in listOf(top, left, right)) {
            drawCircle(tint, radius = 2.4.dp.toPx(), center = point)
        }
    }
}

/**
 * Always-visible live connectivity & Internet Mode banner (`ui-context.md` & Section 7.3b).
 * Communicates state via dot indicator, label, and color together (never color alone).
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
    val localWifiPeers =
        meshStatus.transports.firstOrNull { it.transport == TransportKind.WIFI }?.activePeerCount ?: 0
    val nearbyTotal = meshStatus.blePeerCount + localWifiPeers
    val bleDetail = meshStatus.transports.firstOrNull { it.transport == TransportKind.BLE }?.detail

    val bannerBg = if (isInternet) Color(0xFF991B1B) else MaterialTheme.colorScheme.surfaceContainerLow
    val bannerFg = if (isInternet) Color.White else MaterialTheme.colorScheme.onSurface
    val dotColor =
        when {
            isInternet -> Color(0xFFFCA5A5)
            nearbyTotal > 0 -> MaterialTheme.colorScheme.primary
            bleDetail == "RADIO_DISABLED" || missingMeshPermissions -> Color(0xFFF59E0B)
            else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
        }
    val bannerText = buildBannerLabel(consent, meshStatus, nearbyTotal, missingMeshPermissions, bleDetail)

    Surface(color = bannerBg, contentColor = bannerFg, modifier = Modifier.fillMaxWidth()) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(dotColor))
                    Text(
                        text = bannerText,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (isInternet) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BannerActionPill(
                    isInternet = isInternet,
                    missingMeshPermissions = missingMeshPermissions,
                    onDisableInternet = onDisableInternet,
                    onRequestMeshPermissions = onRequestMeshPermissions,
                    onQuickToggleInternet = onQuickToggleInternet,
                )
            }
            HorizontalDivider(
                thickness = 1.dp,
                color = if (isInternet) Color(0xFF7F1D1D) else MaterialTheme.colorScheme.outlineVariant,
            )
        }
    }
}

private fun buildBannerLabel(
    consent: InternetConsentState,
    meshStatus: MeshStatus,
    nearbyTotal: Int,
    missingMeshPermissions: Boolean,
    bleDetail: String?,
): String {
    val relaySuffix =
        if (consent.configuredRelays.isEmpty()) {
            " • no relays"
        } else {
            " • ${meshStatus.connectedRelayCount}/${consent.configuredRelays.size} relays"
        }
    val queuedSuffix = if (meshStatus.queuedOutboundCount > 0) " • ${meshStatus.queuedOutboundCount} queued" else ""
    return when {
        consent.isBridging -> "INTERNET MODE ON • BRIDGING$relaySuffix"
        consent.isInternetActive -> "INTERNET MODE ON$relaySuffix"
        missingMeshPermissions -> "Allow Bluetooth to auto-connect nearby"
        nearbyTotal > 0 -> "Auto-send ready • $nearbyTotal nearby$queuedSuffix"
        bleDetail == "RADIO_DISABLED" -> "Bluetooth off • Wi-Fi LAN auto-search$queuedSuffix"
        else -> "Offline • Searching nearby$queuedSuffix"
    }
}

@Composable
private fun BannerActionPill(
    isInternet: Boolean,
    missingMeshPermissions: Boolean,
    onDisableInternet: () -> Unit,
    onRequestMeshPermissions: () -> Unit,
    onQuickToggleInternet: () -> Unit,
) {
    val pillPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
    when {
        isInternet ->
            Button(
                onClick = onDisableInternet,
                shape = RoundedCornerShape(999.dp),
                contentPadding = pillPadding,
                modifier = Modifier.heightIn(min = 34.dp),
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = Color.White,
                        contentColor = Color(0xFF991B1B),
                    ),
            ) { Text("Turn off", style = MaterialTheme.typography.labelMedium) }
        missingMeshPermissions ->
            Button(
                onClick = onRequestMeshPermissions,
                shape = RoundedCornerShape(999.dp),
                contentPadding = pillPadding,
                modifier = Modifier.heightIn(min = 34.dp),
            ) { Text("Allow", style = MaterialTheme.typography.labelMedium) }
        else ->
            Surface(
                onClick = onQuickToggleInternet,
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            ) {
                Text(
                    text = "Go Online",
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                )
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
                    text = "Messages will also route through Nostr relays so you can reach contacts far away.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text =
                        "Trade-off: relays can see your IP address and timing. Message content stays " +
                            "end-to-end encrypted.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "While Internet Mode is on, the app turns red. Tap Turn off anytime to go offline.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onAccept,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB91C1C), contentColor = Color.White),
            ) {
                Text("Turn On Internet")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Stay Offline") }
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
                    text = "Bridge mode carries other people's encrypted messages onto and off the internet.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text =
                        "Exposes your IP to relays and uses data/battery (rate-capped and paused below 20% " +
                            "battery when unplugged).",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onAccept,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB91C1C), contentColor = Color.White),
            ) {
                Text("Enable Bridge")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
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
        Text("Device Wiped", style = MaterialTheme.typography.headlineMedium)
        Text(
            text =
                "Hardware wrapping keys, identity keys, contacts, and message history have been destroyed. " +
                    "Internet Mode is OFF.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(onClick = onStartFresh, modifier = Modifier.fillMaxWidth()) {
            Text("Start Fresh")
        }
    }
}
