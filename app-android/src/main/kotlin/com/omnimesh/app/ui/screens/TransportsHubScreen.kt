package com.omnimesh.app.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.omnimesh.app.OmniMeshServiceLocator
import com.omnimesh.app.network.ConnectivityProfileMode
import com.omnimesh.app.network.SatelliteProfileController
import com.omnimesh.app.service.BatteryDutyCyclePolicy
import com.omnimesh.app.ui.qr.AnimatedQrDisplayDialog
import com.omnimesh.app.ui.qr.QrScannerActivity
import com.omnimesh.core.bundle.OmbBundleCodec
import com.omnimesh.core.service.InternetConsentState
import com.omnimesh.core.service.ServiceResult
import com.omnimesh.core.transport.TransportId
import com.omnimesh.transport.nfc.NfcContactExchangeAdapter
import com.omnimesh.transport.qr.AnimatedQrFrame
import com.omnimesh.transport.qr.AnimatedQrTransferController
import com.omnimesh.transport.radio.PublicRadioModeState
import com.omnimesh.transport.sneakernet.SneakernetIoResult
import com.omnimesh.transport.sneakernet.SneakernetStorageAdapter
import kotlinx.coroutines.launch

/**
 * Unified Android Pipes hub wiring Phases 2–8 transports to real codecs, storage, and hardware bridges.
 */
@Composable
public fun TransportsHubScreen(
    consent: InternetConsentState,
    onOpenOnboarding: () -> Unit,
) {
    val context = LocalContext.current
    val satelliteController = remember { SatelliteProfileController() }
    val satellitePolicy by satelliteController.policy.collectAsStateWithLifecycle()
    val batteryDecision = remember { BatteryDutyCyclePolicy.evaluate(batteryPercent = 80, isCharging = false) }
    var radioActive by rememberSaveable { mutableStateOf(false) }
    var radioReceiveOnly by rememberSaveable { mutableStateOf(true) }
    var radioCallsign by rememberSaveable { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (radioActive) {
            item {
                AmberPublicRadioBanner(
                    bannerText = PublicRadioModeState.AMBER_BANNER_TEXT,
                    receiveOnly = radioReceiveOnly,
                    callsign = radioCallsign,
                )
            }
        }
        item { Phase2ZeroRadioSection() }
        item { Phase3WifiDirectSection() }
        item { Phase4UltrasonicSection() }
        item { Phase5LoraHardwareSection() }
        item {
            Phase6RadioAudioSection(
                onRadioBannerStateChanged = { active, rxOnly, callsign ->
                    radioActive = active
                    radioReceiveOnly = rxOnly
                    radioCallsign = callsign
                },
            )
        }
        item {
            Phase7And8Card(
                profileMode = satellitePolicy.profileMode,
                isSlowLink = satellitePolicy.isSlowLinkActive,
                maxMsgBytes = satellitePolicy.maxMessageBytes,
                batteryTier = batteryDecision.tier.name,
                onSelectProfile = { mode ->
                    val evaluated =
                        satelliteController.evaluate(
                            internetMode = consent.mode,
                            profileMode = mode,
                            osDetectedSatellite = SatelliteProfileController.detectOsSatelliteTransport(context),
                        )
                    OmniMeshServiceLocator.applySatelliteSlowLink(evaluated.isSlowLinkActive)
                },
                onOpenOnboarding = onOpenOnboarding,
            )
        }
    }
}

@Composable
private fun Phase2ZeroRadioSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var sneakernetStatus by rememberSaveable { mutableStateOf("Ready for .omb USB/SD/local file picker") }
    var qrStatus by rememberSaveable { mutableStateOf("Ready to show or scan Animated Fountain QR") }
    var outgoingQrFrames by remember { mutableStateOf<List<AnimatedQrFrame>>(emptyList()) }
    val nfcAvailability = remember(context) { NfcContactExchangeAdapter.checkAvailability(context) }

    val exportLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument(SneakernetStorageAdapter.MIME_TYPE),
        ) { uri ->
            uri?.let { scope.launch { sneakernetStatus = exportRealQueuedBundle(context.contentResolver, it) } }
        }
    val importLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { scope.launch { sneakernetStatus = importBundleIntoChat(context.contentResolver, it) } }
        }
    val fountainScannerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val reconstructed = result.data?.getByteArrayExtra(QrScannerActivity.EXTRA_RECONSTRUCTED_BYTES)
            val scannedCount = result.data?.getIntExtra(QrScannerActivity.EXTRA_FOUNTAIN_FRAMES_SCANNED, 0) ?: 0
            if (result.resultCode == Activity.RESULT_OK && reconstructed != null) {
                scope.launch {
                    val outcome = ingestImportedOmbWithCore(reconstructed, TransportId.QR_OPTICAL)
                    qrStatus = "Scanned $scannedCount fountain frame(s) -> $outcome"
                }
            }
        }
    val launchFountainScanner = {
        val intent =
            Intent(context, QrScannerActivity::class.java)
                .putExtra(QrScannerActivity.EXTRA_SCAN_MODE, QrScannerActivity.MODE_FOUNTAIN_STREAM)
        fountainScannerLauncher.launch(intent)
    }
    val cameraPermissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) launchFountainScanner() else qrStatus = "Camera permission needed to scan Animated QR"
        }

    Phase2ZeroRadioCard(
        sneakernetStatus = sneakernetStatus,
        qrStatus = qrStatus,
        nfcAvailabilityText = nfcAvailability.name,
        onExportOmb = {
            exportLauncher.launch(
                SneakernetStorageAdapter.defaultExportFileName(System.currentTimeMillis() / 1_000L),
            )
        },
        onImportOmb = { importLauncher.launch(arrayOf("*/*")) },
        onShowAnimatedQr = {
            scope.launch {
                val (frames, status) = prepareAnimatedQrStream()
                outgoingQrFrames = frames
                qrStatus = status
            }
        },
        onScanAnimatedQr = {
            val hasCam =
                ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED
            if (hasCam) launchFountainScanner() else cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        },
    )
    if (outgoingQrFrames.isNotEmpty()) {
        AnimatedQrDisplayDialog(frames = outgoingQrFrames, onDismiss = { outgoingQrFrames = emptyList() })
    }
}

private suspend fun prepareAnimatedQrStream(): Pair<List<AnimatedQrFrame>, String> {
    val svc = OmniMeshServiceLocator.androidServiceOrNull
    val crypto = OmniMeshServiceLocator.activeCryptoOrNull
    return if (svc == null || crypto == null) {
        emptyList<AnimatedQrFrame>() to "Real runtime inactive"
    } else {
        when (val exported = svc.exportPendingOmbBundle()) {
            is ServiceResult.Failure -> emptyList<AnimatedQrFrame>() to "No queued messages: ${exported.error}"
            is ServiceResult.Success -> {
                val frames =
                    AnimatedQrTransferController.encodePayloadToQrFrames(
                        crypto = crypto,
                        payloadBytes = exported.value,
                        blockSize = 320,
                        repairFrameCount = 12,
                    )
                frames to "Streaming ${frames.size} fountain QR frames (${exported.value.size} B)"
            }
        }
    }
}

private suspend fun exportRealQueuedBundle(
    contentResolver: android.content.ContentResolver,
    uri: android.net.Uri,
): String {
    val androidService = OmniMeshServiceLocator.androidServiceOrNull
    return if (androidService == null) {
        "Real messaging service inactive (cannot export queued messages)"
    } else {
        when (val exported = androidService.exportPendingOmbBundle()) {
            is ServiceResult.Failure -> "Export skipped: ${exported.error}"
            is ServiceResult.Success ->
                when (val io = SneakernetStorageAdapter.exportBundle(contentResolver, uri, exported.value)) {
                    is SneakernetIoResult.Success -> "Exported signed ${io.value}B .omb bundle of queued messages"
                    is SneakernetIoResult.Failure -> "File write failed: ${io.reason}"
                }
        }
    }
}

private suspend fun importBundleIntoChat(
    contentResolver: android.content.ContentResolver,
    uri: android.net.Uri,
): String =
    when (val res = SneakernetStorageAdapter.importBundle(contentResolver, uri)) {
        is SneakernetIoResult.Success -> ingestImportedOmbWithCore(res.value)
        is SneakernetIoResult.Failure -> "Import rejected: ${res.reason}"
    }

private suspend fun ingestImportedOmbWithCore(
    rawBytes: ByteArray,
    transportId: TransportId = TransportId.SNEAKERNET,
): String {
    val androidService = OmniMeshServiceLocator.androidServiceOrNull
    val crypto = OmniMeshServiceLocator.activeCryptoOrNull
    return when {
        androidService != null ->
            when (val res = androidService.importOmbBundle(rawBytes, transportId)) {
                is ServiceResult.Success -> {
                    val r = res.value
                    "Imported ${r.validatedFrames} frame(s): " +
                        "${r.newlyDeliveredMessages} msg(s) delivered, ${r.duplicatesDropped} duplicate(s) skipped"
                }
                is ServiceResult.Failure -> "Import rejected: ${res.error}"
            }
        crypto != null ->
            runCatching {
                OmbBundleCodec.importAndValidateBundle(crypto, rawBytes, System.currentTimeMillis())
            }.fold(
                onSuccess = { b -> "Verified signed .omb (${b.frames.size} frame(s))" },
                onFailure = { err -> "Signature/structure rejected: ${err.message}" },
            )
        else -> "Pre-validated ${rawBytes.size}B .omb bundle (real runtime inactive)"
    }
}

@Composable
private fun AmberPublicRadioBanner(
    bannerText: String,
    receiveOnly: Boolean,
    callsign: String,
) {
    val suffix = if (receiveOnly) "Receive-only" else "Licensed TX ($callsign)"
    Surface(
        color = Color(0xFFD97706),
        contentColor = Color(0xFF1C1917),
        modifier =
            Modifier.fillMaxWidth().semantics {
                liveRegion = LiveRegionMode.Polite
                contentDescription = "Radio mode warning: $bannerText, $suffix"
            },
    ) {
        Text(
            text = "[RADIO] $bannerText • $suffix (encrypted payloads blocked)",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(12.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Suppress("LongParameterList")
@Composable
private fun Phase2ZeroRadioCard(
    sneakernetStatus: String,
    qrStatus: String,
    nfcAvailabilityText: String,
    onExportOmb: () -> Unit,
    onImportOmb: () -> Unit,
    onShowAnimatedQr: () -> Unit,
    onScanAnimatedQr: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Phase 2 — Sneakernet (.omb), Animated QR & NFC", style = MaterialTheme.typography.titleMedium)
            Text(sneakernetStatus, style = MaterialTheme.typography.bodySmall)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(onClick = onExportOmb) { Text("Export .omb") }
                OutlinedButton(onClick = onImportOmb) { Text("Import .omb") }
            }
            Text(qrStatus, style = MaterialTheme.typography.bodySmall)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(onClick = onShowAnimatedQr) { Text("Show Animated QR") }
                OutlinedButton(onClick = onScanAnimatedQr) { Text("Scan Animated QR") }
            }
            Text(
                text =
                    "NFC Contact (< 1 KB): $nfcAvailabilityText — tap tag anytime " +
                        "(Static QR fallback in Contacts)",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Phase7And8Card(
    profileMode: ConnectivityProfileMode,
    isSlowLink: Boolean,
    maxMsgBytes: Int,
    batteryTier: String,
    onSelectProfile: (ConnectivityProfileMode) -> Unit,
    onOpenOnboarding: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Phase 7 — Satellite Slow-Link & Phase 8 — Hardening", style = MaterialTheme.typography.titleMedium)
            Text(
                text =
                    "Profile: ${profileMode.name} | Slow-link: $isSlowLink | " +
                        "Cap: $maxMsgBytes B | Battery: $batteryTier",
                style = MaterialTheme.typography.bodySmall,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ConnectivityProfileMode.entries.forEach { mode ->
                    OutlinedButton(onClick = { onSelectProfile(mode) }) {
                        Text(mode.name.replace("FORCE_", ""))
                    }
                }
            }
            Button(onClick = onOpenOnboarding, modifier = Modifier.fillMaxWidth()) {
                Text("View Transport Onboarding & Unaudited Notice")
            }
        }
    }
}
