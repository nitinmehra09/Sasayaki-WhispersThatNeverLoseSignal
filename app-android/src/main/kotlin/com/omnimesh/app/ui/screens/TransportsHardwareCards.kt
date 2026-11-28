package com.omnimesh.app.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.omnimesh.app.OmniMeshServiceLocator
import com.omnimesh.core.compact.TinyAudioFrame
import com.omnimesh.core.compact.TinyAudioFrameCodec
import com.omnimesh.core.compact.TinyAudioFrameType
import com.omnimesh.core.publicmode.AmateurRadioPublicCodec
import com.omnimesh.core.service.ServiceResult
import com.omnimesh.core.store.Bytes
import com.omnimesh.core.transport.TransportId
import com.omnimesh.transport.audio.AndroidUltrasonicAudioModem
import com.omnimesh.transport.audio.AudioSendResult
import com.omnimesh.transport.audio.UltrasonicAudioAdapter
import com.omnimesh.transport.lora.AndroidMeshtasticHardwareBridge
import com.omnimesh.transport.lora.LoraLinkMedium
import com.omnimesh.transport.lora.LoraRegion
import com.omnimesh.transport.lora.MeshtasticBridgeAdapter
import com.omnimesh.transport.radio.AndroidAcousticRadioModem
import com.omnimesh.transport.radio.PublicRadioFrame
import com.omnimesh.transport.radio.RadioPublicAudioAdapter
import com.omnimesh.transport.radio.RadioTransmitResult
import com.omnimesh.transport.wifi.AndroidWifiDirectBridge
import com.omnimesh.transport.wifi.WifiResumableClient
import com.omnimesh.transport.wifi.WifiResumableServer
import com.omnimesh.transport.wifi.WifiUpgradeCoordinator
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Phase3WifiDirectSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val wifiCaps = remember(context) { WifiUpgradeCoordinator.inspectCapabilities(context) }
    val wifiBridge = remember(context) { AndroidWifiDirectBridge(context) }
    val wifiStatus by wifiBridge.status.collectAsStateWithLifecycle()
    var transferStatus by rememberSaveable { mutableStateOf("Idle — discover peers to upgrade for resumable files") }
    val activeServer = remember { mutableStateOf<WifiResumableServer?>(null) }

    DisposableEffect(wifiBridge) {
        onDispose {
            activeServer.value?.stop()
            wifiBridge.stop()
        }
    }
    val wifiPerm =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
    val permLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) wifiBridge.startDiscovery() else transferStatus = "Wi-Fi permission denied"
        }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Phase 3 — Wi-Fi Direct / Aware Resumable Transfer", style = MaterialTheme.typography.titleMedium)
            Text(
                text =
                    "Direct: ${wifiCaps.supportsWifiDirect} | Aware: ${wifiCaps.supportsWifiAware} | " +
                        "${wifiStatus.lastMessage}",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(transferStatus, style = MaterialTheme.typography.bodySmall)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = {
                        if (wifiBridge.hasRequiredWifiPermissions()) {
                            wifiBridge.startDiscovery()
                        } else {
                            permLauncher.launch(wifiPerm)
                        }
                    },
                ) { Text("Discover Wi-Fi") }
                OutlinedButton(
                    onClick = {
                        val crypto = OmniMeshServiceLocator.activeCryptoOrNull
                        if (crypto != null && activeServer.value == null) {
                            val srv =
                                WifiResumableServer(crypto) { _, bytes ->
                                    OmniMeshServiceLocator.androidServiceOrNull?.importOmbBundle(
                                        bytes,
                                        TransportId.WIFI,
                                    )
                                }
                            transferStatus =
                                runCatching { srv.start(scope) }.fold(
                                    onSuccess = { port ->
                                        activeServer.value = srv
                                        "Listening on TCP :$port for resumable bundles"
                                    },
                                    onFailure = { err ->
                                        srv.stop()
                                        "Could not start receiver: ${err.message ?: "port busy"}"
                                    },
                                )
                        }
                    },
                ) { Text("Start Receiver") }
                OutlinedButton(
                    onClick = {
                        val host = wifiStatus.groupOwnerAddress
                        val crypto = OmniMeshServiceLocator.activeCryptoOrNull
                        val svc = OmniMeshServiceLocator.androidServiceOrNull
                        if (host != null && crypto != null && svc != null) {
                            scope.launch {
                                transferStatus = sendQueuedOverWifi(host, crypto, svc)
                            }
                        } else {
                            transferStatus = "Connect to a Wi-Fi Direct group owner first"
                        }
                    },
                ) { Text("Send Bundle") }
                OutlinedButton(
                    onClick = {
                        activeServer.value?.stop()
                        activeServer.value = null
                        wifiBridge.stop()
                        transferStatus = "Stopped"
                    },
                ) { Text("Stop") }
            }
            wifiStatus.peers.forEach { peer ->
                OutlinedButton(onClick = { wifiBridge.connectToPeer(peer.deviceAddress) }) {
                    Text("Connect: ${peer.deviceName}")
                }
            }
        }
    }
}

private suspend fun sendQueuedOverWifi(
    host: String,
    crypto: com.omnimesh.core.crypto.CryptoBackend,
    svc: com.omnimesh.app.AndroidOmniMeshService,
): String =
    when (val exported = svc.exportPendingOmbBundle()) {
        is ServiceResult.Failure -> "Nothing queued to send: ${exported.error}"
        is ServiceResult.Success -> {
            val client = WifiResumableClient(crypto)
            val (manifest, chunks) = client.prepareTransfer("queue.omb", "application/octet-stream", exported.value)
            val res = client.sendResumable(host, WifiResumableServer.DEFAULT_TRANSFER_PORT, manifest, chunks)
            if (res.completed) {
                "Verified Wi-Fi transfer complete (${res.chunksSentThisAttempt}/${res.totalChunks} chunks)"
            } else {
                "Wi-Fi transfer paused: ${res.errorReason}"
            }
        }
    }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Phase4UltrasonicSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val modem = remember(context) { AndroidUltrasonicAudioModem(context) }
    val adapter = remember(modem) { UltrasonicAudioAdapter(modem) }
    val cal by adapter.calibration.collectAsStateWithLifecycle()
    var audioStatus by rememberSaveable { mutableStateOf("Ready — real 14.8/16.0 kHz speaker & mic FSK modem") }

    val micPermLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            adapter.updateCalibration(modem.currentMediaVolumeFraction(), cal.noiseFloor, granted)
            if (granted) {
                scope.launch {
                    audioStatus = "Listening 7s for ultrasonic ping..."
                    val (floor, decoded) = modem.listenAndDecode(7_000L)
                    adapter.updateCalibration(modem.currentMediaVolumeFraction(), floor, true)
                    audioStatus = formatDecodedUltrasonic(decoded, floor.name)
                }
            } else {
                audioStatus = "Microphone permission needed to listen"
            }
        }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Phase 4 — Experimental Ultrasonic Audio Hop", style = MaterialTheme.typography.titleMedium)
            Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
                Text(
                    text =
                        "EXPERIMENTAL • Speaker/Mic BFSK (~50–64 B) • " +
                            "Vol ${(modem.currentMediaVolumeFraction() * 100).toInt()}% • ${cal.noiseFloor.name}",
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(8.dp),
                )
            }
            Text(audioStatus, style = MaterialTheme.typography.bodySmall)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = {
                        scope.launch {
                            val fp =
                                OmniMeshServiceLocator.service.localIdentity.value
                                    ?.fingerprint
                                    ?.take(23) ?: "OMNIMESH-PING"
                            val frame =
                                TinyAudioFrameCodec.encode(
                                    TinyAudioFrame(
                                        type = TinyAudioFrameType.FINGERPRINT,
                                        shortMsgId = Bytes.copyOf(byteArrayOf(0x01, 0x02, 0x03, 0x04)),
                                        payload = Bytes.copyOf("FP:$fp".toByteArray(Charsets.UTF_8)),
                                    ),
                                )
                            adapter.updateCalibration(
                                modem.currentMediaVolumeFraction(),
                                cal.noiseFloor,
                                modem.hasRecordAudioPermission(),
                            )
                            audioStatus =
                                when (val res = adapter.sendTinyPayload(frame)) {
                                    is AudioSendResult.Transmitted -> "Emitted ${frame.size}B ultrasonic ping"
                                    is AudioSendResult.Rejected -> "Rejected: ${res.reason}"
                                }
                        }
                    },
                ) { Text("Emit Ping (Speaker)") }
                OutlinedButton(
                    onClick = {
                        if (modem.hasRecordAudioPermission()) {
                            scope.launch {
                                audioStatus = "Listening 7s for ultrasonic ping..."
                                val (floor, decoded) = modem.listenAndDecode(7_000L)
                                adapter.updateCalibration(modem.currentMediaVolumeFraction(), floor, true)
                                audioStatus = formatDecodedUltrasonic(decoded, floor.name)
                            }
                        } else {
                            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    },
                ) { Text("Listen 7s (Mic)") }
            }
        }
    }
}

private fun formatDecodedUltrasonic(
    decoded: ByteArray?,
    floorName: String,
): String =
    if (decoded == null) {
        "No ultrasonic frame detected (noise floor: $floorName)"
    } else {
        runCatching { TinyAudioFrameCodec.decode(decoded) }.fold(
            onSuccess = { frame ->
                "Decoded ${frame.type.name}: ${frame.payload.toByteArray().toString(Charsets.UTF_8)}"
            },
            onFailure = { "Decoded ${decoded.size}B raw ultrasonic payload" },
        )
    }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Phase5LoraHardwareSection() {
    val context = LocalContext.current
    val bridge = remember(context) { AndroidMeshtasticHardwareBridge(context) }
    val adapter = remember(bridge) { MeshtasticBridgeAdapter(bridge) }
    val status by adapter.status.collectAsStateWithLifecycle()
    var hwNote by rememberSaveable { mutableStateOf("Connect a Meshtastic ESP32 LoRa node via USB-OTG or BLE") }

    DisposableEffect(bridge) { onDispose { bridge.disconnect() } }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Phase 5 — LoRa / Meshtastic Hardware Bridge", style = MaterialTheme.typography.titleMedium)
            Text(
                text = "Node: ${status.pairedNodeName ?: "Not connected"} | Region: ${status.region.label} | Max 200 B",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(hwNote, style = MaterialTheme.typography.bodySmall)
            if (status.isAirtimeWarningActive) {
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
                Button(
                    onClick = {
                        val usbDevices = bridge.listAttachedUsbSerialDevices()
                        val first = usbDevices.firstOrNull()
                        if (first == null) {
                            hwNote = "No USB-OTG Meshtastic device attached (plug in ESP32 LoRa board)"
                        } else if (bridge.connectUsbNode(first)) {
                            adapter.pairNode(first.deviceName, LoraLinkMedium.USB_OTG)
                            hwNote = "Connected USB-OTG Meshtastic node: ${first.deviceName}"
                        } else {
                            hwNote = "USB permission required for ${first.deviceName}"
                        }
                    },
                ) { Text("Connect USB-OTG") }
                if (status.pairedNodeName != null) {
                    OutlinedButton(
                        onClick = {
                            bridge.disconnect()
                            adapter.unpairNode()
                            hwNote = "Disconnected Meshtastic hardware bridge"
                        },
                    ) { Text("Disconnect") }
                }
                listOf(LoraRegion.IN_865, LoraRegion.EU_868, LoraRegion.US_915).forEach { band ->
                    OutlinedButton(onClick = { adapter.selectRegion(band) }) { Text(band.name) }
                }
            }
        }
    }
}

@Composable
internal fun Phase6RadioAudioSection(onRadioBannerStateChanged: (Boolean, Boolean, String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val modem = remember(context) { AndroidAcousticRadioModem(context) }
    val adapter = remember(modem) { RadioPublicAudioAdapter(modem) }
    val radioState by adapter.state.collectAsStateWithLifecycle()
    var callsign by rememberSaveable { mutableStateOf("") }
    var lastDecoded by rememberSaveable { mutableStateOf("Receive-only default; encrypted payloads strictly blocked") }

    val micPermLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                scope.launch {
                    lastDecoded = "Listening 8s for AFSK signed public frame..."
                    lastDecoded = decodeCapturedRadioAudio(modem.listenAndDemodulateOnce(8_000L), adapter)
                }
            } else {
                lastDecoded = "Microphone permission needed to decode radio audio"
            }
        }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "Phase 6 — Radio Audio (Signed-Only Public Mode)",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(lastDecoded, style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        adapter.startReceiveOnly()
                        onRadioBannerStateChanged(true, true, "")
                    },
                ) { Text("Receive-Only") }
                OutlinedButton(
                    onClick = {
                        val hasMic =
                            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                                PackageManager.PERMISSION_GRANTED
                        if (hasMic) {
                            scope.launch {
                                lastDecoded = "Listening 8s for AFSK signed public frame..."
                                lastDecoded = decodeCapturedRadioAudio(modem.listenAndDemodulateOnce(8_000L), adapter)
                            }
                        } else {
                            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    },
                ) { Text("Listen 8s (AFSK)") }
                if (radioState.isActive) {
                    OutlinedButton(
                        onClick = {
                            adapter.stop()
                            onRadioBannerStateChanged(false, true, "")
                        },
                    ) { Text("Stop") }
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
                OutlinedButton(
                    onClick = {
                        if (adapter.enableLicensedTransmit(callsign, confirmedAmateurLicence = true)) {
                            onRadioBannerStateChanged(true, false, callsign.trim().uppercase())
                            lastDecoded = "Licensed TX ready for ${callsign.trim().uppercase()}"
                        }
                    },
                    enabled = callsign.isNotBlank(),
                ) { Text(if (radioState.canTransmit) "TX Ready" else "Enable TX") }
            }
            if (radioState.canTransmit) {
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            lastDecoded = transmitPublicBeacon(adapter, radioState.licensedCallsign)
                        }
                    },
                ) { Text("Transmit Signed Public Beacon") }
            }
        }
    }
}

private fun decodeCapturedRadioAudio(
    raw: ByteArray?,
    adapter: RadioPublicAudioAdapter,
): String {
    val crypto = OmniMeshServiceLocator.activeCryptoOrNull
    return when {
        raw == null -> "No AFSK public frame received"
        crypto == null -> "Real crypto inactive"
        else ->
            adapter.decodeAndVerifyInbound(crypto, raw).fold(
                onSuccess = { msg -> "Verified public msg from ${msg.callsign}: ${msg.plaintext}" },
                onFailure = { err -> "Rejected frame: ${err.message}" },
            )
    }
}

private suspend fun transmitPublicBeacon(
    adapter: RadioPublicAudioAdapter,
    callsign: String,
): String {
    val svc = OmniMeshServiceLocator.androidServiceOrNull
    val crypto = OmniMeshServiceLocator.activeCryptoOrNull
    val identity = svc?.localIdentity?.value
    return if (svc == null || crypto == null || identity == null) {
        "Real runtime inactive"
    } else {
        val rawSigned =
            runCatching {
                AmateurRadioPublicCodec.createAndSign(
                    crypto = crypto,
                    keyStore = svc.activeKeyStoreOrNull ?: error("Keystore unavailable"),
                    callsign = callsign,
                    plaintext = "CQ DE $callsign OMNIMESH PUBLIC BEACON",
                    createdAtMs = System.currentTimeMillis(),
                )
            }.getOrNull()
        if (rawSigned == null) {
            "Could not sign public beacon"
        } else {
            val res =
                adapter.transmitPublicSigned(
                    PublicRadioFrame(
                        msgTypeByte = RadioPublicAudioAdapter.PUBLIC_SIGNED_MSG_TYPE,
                        isEncryptedPayload = false,
                        callsign = callsign,
                        signedPlaintextBytes = rawSigned,
                    ),
                )
            when (res) {
                RadioTransmitResult.TransmittedPublicSigned -> "Transmitted AFSK signed public beacon ($callsign)"
                is RadioTransmitResult.Rejected -> "Blocked: ${res.reason}"
            }
        }
    }
}
