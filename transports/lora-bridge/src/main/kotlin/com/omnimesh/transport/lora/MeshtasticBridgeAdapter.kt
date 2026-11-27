package com.omnimesh.transport.lora

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Regulatory LoRa frequency bands. Transmit is blocked while [UNSET] so users must explicitly
 * select their local legal band (e.g., India 865–867 MHz delicensed band per §9).
 */
public enum class LoraRegion(
    public val label: String,
    public val dutyCycleCapPercent: Float,
) {
    UNSET("Unset (Select Region)", 0f),
    IN_865("India (865–867 MHz)", 10f),
    EU_868("Europe (868 MHz)", 1f),
    US_915("North America (902–928 MHz)", 10f),
    ANZ_915("Australia / NZ (915 MHz)", 10f),
    JP_920("Japan (920 MHz)", 10f),
}

public enum class LoraLinkMedium {
    NONE,
    BLUETOOTH_LE,
    USB_OTG,
}

public data class LoraNodeStatus(
    val pairedNodeName: String? = null,
    val linkMedium: LoraLinkMedium = LoraLinkMedium.NONE,
    val region: LoraRegion = LoraRegion.UNSET,
    val rssiDbm: Int? = null,
    val snrDb: Float? = null,
    val channelUtilizationPercent: Float = 0f,
    val airtimeUtilizationPercent: Float = 0f,
) {
    public val isAirtimeWarningActive: Boolean
        get() =
            region != LoraRegion.UNSET &&
                airtimeUtilizationPercent >= region.dutyCycleCapPercent * AIRTIME_WARNING_RATIO

    public companion object {
        private const val AIRTIME_WARNING_RATIO: Float = 0.8f
    }
}

public sealed interface LoraSendResult {
    public data object QueuedToRadio : LoraSendResult

    public data class Rejected(
        val reason: String,
    ) : LoraSendResult
}

/**
 * Pluggable Meshtastic BLE/USB-OTG protobuf link bridge (Phase 5 hardware integration).
 */
public interface MeshtasticLinkBridge {
    public suspend fun sendPrivateAppPacket(encryptedPacket: ByteArray): Boolean
}

/**
 * Phase 5 LoRa / Meshtastic phone bridge controller (`OmniMesh-Project-Doc.md` Phase 5).
 * Enforces explicit region selection, `<= 200`-byte narrow-link packet bounds, signal telemetry,
 * and airtime/duty-cycle warnings.
 */
public class MeshtasticBridgeAdapter(
    private val linkBridge: MeshtasticLinkBridge,
) {
    private val _status = MutableStateFlow(LoraNodeStatus())
    public val status: StateFlow<LoraNodeStatus> = _status.asStateFlow()

    public fun pairNode(
        nodeName: String,
        medium: LoraLinkMedium,
    ) {
        _status.value = _status.value.copy(pairedNodeName = nodeName.trim(), linkMedium = medium)
    }

    public fun unpairNode() {
        _status.value =
            _status.value.copy(pairedNodeName = null, linkMedium = LoraLinkMedium.NONE, rssiDbm = null, snrDb = null)
    }

    public fun selectRegion(region: LoraRegion) {
        _status.value = _status.value.copy(region = region)
    }

    public fun updateTelemetry(
        rssiDbm: Int,
        snrDb: Float,
        channelUtilizationPercent: Float,
        airtimeUtilizationPercent: Float,
    ) {
        _status.value =
            _status.value.copy(
                rssiDbm = rssiDbm,
                snrDb = snrDb,
                channelUtilizationPercent = channelUtilizationPercent.coerceIn(0f, 100f),
                airtimeUtilizationPercent = airtimeUtilizationPercent.coerceIn(0f, 100f),
            )
    }

    public suspend fun sendEncryptedPacket(packet: ByteArray): LoraSendResult {
        val current = _status.value
        return when {
            current.pairedNodeName == null || current.linkMedium == LoraLinkMedium.NONE ->
                LoraSendResult.Rejected("No LoRa / Meshtastic node paired")
            current.region == LoraRegion.UNSET ->
                LoraSendResult.Rejected("Select your legal LoRa region before transmitting")
            packet.isEmpty() || packet.size > MAX_LORA_PACKET_BYTES ->
                LoraSendResult.Rejected("LoRa packet must be 1..$MAX_LORA_PACKET_BYTES bytes (got ${packet.size})")
            linkBridge.sendPrivateAppPacket(packet.copyOf()) -> LoraSendResult.QueuedToRadio
            else -> LoraSendResult.Rejected("Meshtastic node rejected packet")
        }
    }

    public companion object {
        public const val TRANSPORT_ID: String = "lora-bridge"
        public const val MAX_LORA_PACKET_BYTES: Int = 200
        public const val RECOMMENDED_MAX_HOPS: Int = 3
    }
}
