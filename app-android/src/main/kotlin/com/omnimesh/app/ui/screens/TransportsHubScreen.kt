package com.omnimesh.app.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.omnimesh.app.OmniMeshServiceLocator
import com.omnimesh.app.network.ConnectivityProfileMode
import com.omnimesh.app.network.SatelliteProfileController
import com.omnimesh.app.service.BatteryDutyCyclePolicy
import com.omnimesh.core.bundle.OmbBundleCodec
import com.omnimesh.core.service.InternetConsentState
import com.omnimesh.transport.audio.AudioNoiseFloor
import com.omnimesh.transport.audio.UltrasonicAudioAdapter
import com.omnimesh.transport.audio.UltrasonicModemBridge
import com.omnimesh.transport.lora.LoraLinkMedium
import com.omnimesh.transport.lora.LoraRegion
import com.omnimesh.transport.lora.MeshtasticBridgeAdapter
import com.omnimesh.transport.lora.MeshtasticLinkBridge
import com.omnimesh.transport.nfc.NfcContactExchangeAdapter
import com.omnimesh.transport.qr.AnimatedQrFrame
import com.omnimesh.transport.qr.AnimatedQrTransferController
import com.omnimesh.transport.qr.FountainDecoderBridge
import com.omnimesh.transport.radio.AcousticRadioModem
import com.omnimesh.transport.radio.RadioPublicAudioAdapter
import com.omnimesh.transport.sneakernet.SneakernetIoResult
import com.omnimesh.transport.sneakernet.SneakernetStorageAdapter
import com.omnimesh.transport.wifi.WifiUpgradeCoordinator

private class TransportsHubControllers {
    val qrController =
        AnimatedQrTransferController(
            FountainDecoderBridge { expectedLen, _, frames ->
                if (frames.size >= 3) ByteArray(expectedLen) else null
            },
        )
    val audioAdapter =
        UltrasonicAudioAdapter(
            object : UltrasonicModemBridge {
                override suspend fun emitTonePayload(payload: ByteArray): Boolean = true
            },
        )
    val loraAdapter =
        MeshtasticBridgeAdapter(
            object : MeshtasticLinkBridge {
                override suspend fun sendPrivateAppPacket(encryptedPacket: ByteArray): Boolean = true
            },
        )
    val radioAdapter =
        RadioPublicAudioAdapter(
            object : AcousticRadioModem {
                override suspend fun modulatePublicFrame(bytes: ByteArray): Boolean = true
            },
        )
    val satelliteController = SatelliteProfileController()
}

/**
 * Unified Person B Android UI hub for Phases 2–8 transport controls, banners, and diagnostics
 * (pre-gate scaffolds awaiting Person A's per-phase core codecs & physical hardware runs).
 */
@Composable
public fun TransportsHubScreen(
    consent: InternetConsentState,
    onOpenOnboarding: () -> Unit,
) {
    val context = LocalContext.current
    val controllers = remember { TransportsHubControllers() }
    var sneakernetStatus by rememberSaveable { mutableStateOf("Ready for .omb USB/SD/local file picker") }

    val qrProgress by controllers.qrController.progress.collectAsStateWithLifecycle()
    val audioCal by controllers.audioAdapter.calibration.collectAsStateWithLifecycle()
    val loraStatus by controllers.loraAdapter.status.collectAsStateWithLifecycle()
    val radioState by controllers.radioAdapter.state.collectAsStateWithLifecycle()
    val satellitePolicy by controllers.satelliteController.policy.collectAsStateWithLifecycle()

    val nfcAvailability = remember(context) { NfcContactExchangeAdapter.checkAvailability(context) }
    val wifiCaps = remember(context) { WifiUpgradeCoordinator.inspectCapabilities(context) }
    val batteryDecision = remember { BatteryDutyCyclePolicy.evaluate(batteryPercent = 80, isCharging = false) }

    val exportLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument(SneakernetStorageAdapter.MIME_TYPE),
        ) { uri ->
            uri?.let { sneakernetStatus = exportSampleBundle(context.contentResolver, it) }
        }
    val importLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { sneakernetStatus = importBundleStatus(context.contentResolver, it) }
        }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (radioState.isActive) {
            item { AmberPublicRadioBanner(radioState.bannerText, radioState.receiveOnly, radioState.licensedCallsign) }
        }
        item {
            Phase2ZeroRadioCard(
                sneakernetStatus = sneakernetStatus,
                qrProgress = qrProgress.progressFraction,
                qrReceivedFrames = qrProgress.receivedUniqueFrames,
                qrPaused = qrProgress.isPaused,
                nfcAvailabilityText = nfcAvailability.name,
                onExportOmb = {
                    exportLauncher.launch(
                        SneakernetStorageAdapter.defaultExportFileName(System.currentTimeMillis() / 1_000L),
                    )
                },
                onImportOmb = { importLauncher.launch(arrayOf("*/*")) },
                onSimulateQrFrame = {
                    val idx = qrProgress.receivedUniqueFrames
                    val frame = AnimatedQrFrame("demo-qr", 2_048, "abcd", idx, 3, ByteArray(350) { idx.toByte() })
                    controllers.qrController.onScannedQrText(frame.encodeToQrText())
                },
                onToggleQrPause = {
                    if (qrProgress.isPaused) controllers.qrController.resume() else controllers.qrController.pause()
                },
                onResetQr = { controllers.qrController.reset() },
            )
        }
        item {
            Phase3And4Card(
                supportsWifiDirect = wifiCaps.supportsWifiDirect,
                supportsWifiAware = wifiCaps.supportsWifiAware,
                audioNoiseFloor = audioCal.noiseFloor,
                audioVolumePercent = (audioCal.volumeFraction * 100).toInt(),
                onCycleNoise = {
                    val next =
                        if (audioCal.noiseFloor == AudioNoiseFloor.QUIET_OPTIMAL) {
                            AudioNoiseFloor.MODERATE_RETRY_LIKELY
                        } else {
                            AudioNoiseFloor.QUIET_OPTIMAL
                        }
                    controllers.audioAdapter.updateCalibration(
                        audioCal.volumeFraction,
                        next,
                        audioCal.micPermissionGranted,
                    )
                },
            )
        }
        item {
            Phase5LoraCard(
                pairedNode = loraStatus.pairedNodeName,
                region = loraStatus.region,
                airtimeWarning = loraStatus.isAirtimeWarningActive,
                onSelectRegion = controllers.loraAdapter::selectRegion,
                onToggleMockPair = { toggleMockLoraPair(controllers.loraAdapter, loraStatus.pairedNodeName) },
            )
        }
        item {
            Phase6RadioCard(
                isActive = radioState.isActive,
                receiveOnly = radioState.receiveOnly,
                canTransmit = radioState.canTransmit,
                onStartReceiveOnly = { controllers.radioAdapter.startReceiveOnly() },
                onEnableLicensedTx = { callsign -> controllers.radioAdapter.enableLicensedTransmit(callsign, true) },
                onStop = { controllers.radioAdapter.stop() },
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
                        controllers.satelliteController.evaluate(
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

private fun exportSampleBundle(
    contentResolver: android.content.ContentResolver,
    uri: android.net.Uri,
): String {
    val sample = SneakernetStorageAdapter.OMB_MAGIC + "phase2-sample-bundle".encodeToByteArray()
    return when (val res = SneakernetStorageAdapter.exportBundle(contentResolver, uri, sample)) {
        is SneakernetIoResult.Success -> "Exported ${res.value}B .omb bundle"
        is SneakernetIoResult.Failure -> "Export failed: ${res.reason}"
    }
}

private fun importBundleStatus(
    contentResolver: android.content.ContentResolver,
    uri: android.net.Uri,
): String =
    when (val res = SneakernetStorageAdapter.importBundle(contentResolver, uri)) {
        is SneakernetIoResult.Success -> validateImportedOmbWithCore(res.value)
        is SneakernetIoResult.Failure -> "Import rejected: ${res.reason}"
    }

private fun validateImportedOmbWithCore(rawBytes: ByteArray): String {
    val crypto = OmniMeshServiceLocator.activeCryptoOrNull
    return if (crypto == null) {
        "Pre-validated ${rawBytes.size}B .omb bundle (real crypto inactive in preview mode)"
    } else {
        runCatching {
            OmbBundleCodec.importAndValidateBundle(crypto, rawBytes, System.currentTimeMillis())
        }.fold(
            onSuccess = { bundle ->
                "Verified signed .omb bundle (${bundle.frames.size} frame(s), ${rawBytes.size}B)"
            },
            onFailure = { err -> "Signature/structure rejected: ${err.message}" },
        )
    }
}

private fun toggleMockLoraPair(
    adapter: MeshtasticBridgeAdapter,
    currentNode: String?,
) {
    if (currentNode == null) {
        adapter.pairNode("Meshtastic-ESP32", LoraLinkMedium.BLUETOOTH_LE)
        adapter.updateTelemetry(-96, 7.5f, 6f, 2f)
    } else {
        adapter.unpairNode()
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
    qrProgress: Float,
    qrReceivedFrames: Int,
    qrPaused: Boolean,
    nfcAvailabilityText: String,
    onExportOmb: () -> Unit,
    onImportOmb: () -> Unit,
    onSimulateQrFrame: () -> Unit,
    onToggleQrPause: () -> Unit,
    onResetQr: () -> Unit,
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
            Text("Animated QR Progress: $qrReceivedFrames frames (${(qrProgress * 100).toInt()}%)")
            LinearProgressIndicator(progress = { qrProgress }, modifier = Modifier.fillMaxWidth())
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(onClick = onSimulateQrFrame) { Text("+ QR Frame") }
                OutlinedButton(onClick = onToggleQrPause) { Text(if (qrPaused) "Resume QR" else "Pause QR") }
                OutlinedButton(onClick = onResetQr) { Text("Reset") }
            }
            Text(
                text = "NFC Contact (< 1 KB): $nfcAvailabilityText (Static QR fallback ready)",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun Phase3And4Card(
    supportsWifiDirect: Boolean,
    supportsWifiAware: Boolean,
    audioNoiseFloor: AudioNoiseFloor,
    audioVolumePercent: Int,
    onCycleNoise: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Phase 3 — Wi-Fi Upgrade & Phase 4 — Ultrasonic Audio", style = MaterialTheme.typography.titleMedium)
            Text(
                text =
                    "Wi-Fi Direct: $supportsWifiDirect | Wi-Fi Aware: $supportsWifiAware " +
                        "(resumable chunks; images <= 1600 px)",
                style = MaterialTheme.typography.bodySmall,
            )
            Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
                Text(
                    text =
                        "EXPERIMENTAL • Ultrasonic Audio (~50–64 B) • " +
                            "Vol $audioVolumePercent% • ${audioNoiseFloor.name}",
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(8.dp),
                )
            }
            OutlinedButton(onClick = onCycleNoise) { Text("Calibrate Noise Floor") }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Phase5LoraCard(
    pairedNode: String?,
    region: LoraRegion,
    airtimeWarning: Boolean,
    onSelectRegion: (LoraRegion) -> Unit,
    onToggleMockPair: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Phase 5 — LoRa / Meshtastic Bridge (Hardware)", style = MaterialTheme.typography.titleMedium)
            Text(
                text = "Node: ${pairedNode ?: "Not paired"} | Region: ${region.label} | Max packet: 200 B",
                style = MaterialTheme.typography.bodySmall,
            )
            if (airtimeWarning) {
                Text(
                    text = "Airtime duty-cycle warning active",
                    color = Color(0xFFB91C1C),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Button(onClick = onToggleMockPair) { Text(if (pairedNode == null) "Pair Node" else "Unpair") }
                listOf(LoraRegion.IN_865, LoraRegion.EU_868, LoraRegion.US_915).forEach { band ->
                    OutlinedButton(onClick = { onSelectRegion(band) }) { Text(band.name) }
                }
            }
        }
    }
}

@Composable
private fun Phase6RadioCard(
    isActive: Boolean,
    receiveOnly: Boolean,
    canTransmit: Boolean,
    onStartReceiveOnly: () -> Unit,
    onEnableLicensedTx: (String) -> Unit,
    onStop: () -> Unit,
) {
    var callsign by rememberSaveable { mutableStateOf("") }
    val modeLabel =
        when {
            !isActive -> "Stopped"
            receiveOnly -> "Receive-Only"
            else -> "Licensed TX"
        }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "Phase 6 — Radio Audio (Separate Signed-Only Public Mode)",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = "Receive-first default. Encrypted traffic is strictly forbidden on amateur bands.",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onStartReceiveOnly) { Text("Receive-Only") }
                if (isActive) {
                    OutlinedButton(onClick = onStop) { Text("Stop Radio") }
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = callsign,
                    onValueChange = { callsign = it },
                    modifier = Modifier.weight(1f),
                    label = { Text("Licensed Callsign") },
                    singleLine = true,
                )
                OutlinedButton(onClick = { onEnableLicensedTx(callsign) }, enabled = callsign.isNotBlank()) {
                    Text(if (canTransmit) "TX Ready" else "Enable TX")
                }
            }
            Text("Mode: $modeLabel", style = MaterialTheme.typography.labelSmall)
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
