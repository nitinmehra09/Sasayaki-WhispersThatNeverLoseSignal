package com.omnimesh.core.transport

import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.TransportKind
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Stable identifier for each transport adapter implementation.
 *
 * Draft contract (Phase 0 `A0.1`, aligned during `AB0.1`) — pending joint `AB0.2` freeze.
 * Full semantics and shared conformance tests (`TC-01`..`TC-11`) are specified in `docs/transport-contract.md`.
 */
public enum class TransportId(
    public val wireName: String,
    public val kind: TransportKind,
) {
    FAKE(wireName = "fake", kind = TransportKind.UNKNOWN),
    BLE(wireName = "ble", kind = TransportKind.BLE),
    INTERNET_NOSTR(wireName = "internet-nostr", kind = TransportKind.INTERNET_NOSTR),
    SNEAKERNET(wireName = "sneakernet", kind = TransportKind.SNEAKERNET),
    QR_OPTICAL(wireName = "qr-optical", kind = TransportKind.QR_OPTICAL),
    WIFI(wireName = "wifi", kind = TransportKind.WIFI),
    AUDIO(wireName = "audio", kind = TransportKind.AUDIO),
    LORA(wireName = "lora", kind = TransportKind.LORA),
    RADIO_PUBLIC(wireName = "radio-public", kind = TransportKind.RADIO_PUBLIC),
}

/**
 * Policy category used by `core/routing` to enforce global opt-in rules.
 */
public enum class TransportCategory {
    LOCAL_RADIO,
    INTERNET,
    ZERO_RADIO,
    VIRTUAL,
}

/**
 * Explicit adapter lifecycle state.
 */
public enum class TransportState {
    STOPPED,
    STARTING,
    RUNNING,
    STOPPING,
    ERROR,
}

/**
 * Non-fatal reason explaining why [Transport.isAvailable] is currently false.
 */
public enum class TransportUnavailabilityReason {
    NONE,
    STOPPED,
    PERMISSION_MISSING,
    RADIO_DISABLED,
    NO_PEERS,
    NO_NETWORK,
    INTERNET_DISABLED,
    ERROR,
}

/**
 * Opaque, transport-scoped neighbor handle (e.g., rotating BLE session token,
 * virtual node ID, or relay identifier). Never persisted across app restarts.
 */
@JvmInline
public value class PeerId(
    public val value: String,
) {
    init {
        require(value.isNotBlank()) { "PeerId must not be blank" }
    }
}

public enum class LatencyClass {
    FAST,
    MEDIUM,
    SLOW,
    DELAYED,
}

public enum class ImpactLevel {
    LOW,
    MEDIUM,
    HIGH,
}

public enum class PrivacyExposure {
    LOCAL_PROXIMITY,
    INTERNET_METADATA,
}

public data class TransportCost(
    val latencyClass: LatencyClass,
    val batteryImpact: ImpactLevel,
    val privacyExposure: PrivacyExposure,
    val metered: Boolean,
    val isOneWay: Boolean = false,
)

/**
 * Single opaque wire frame received from a transport adapter.
 * Defensively copies the payload so callers and adapters never share mutable byte arrays.
 */
public class InboundFrame(
    public val transportId: TransportId,
    bytes: ByteArray,
    public val fromPeer: PeerId?,
    public val receivedAtMonotonicMs: Long,
    public val receivedAtWallMs: Long,
) {
    private val payload: ByteArray = bytes.copyOf()

    public val bytes: ByteArray
        get() = payload.copyOf()

    public val size: Int
        get() = payload.size
}

/**
 * Outcome of attempting to transmit a single opaque wire frame.
 */
public sealed interface SendResult {
    public data object Sent : SendResult

    public data class TransientFailure(
        val reason: String,
        val retryAfterMs: Long? = null,
    ) : SendResult

    public data class PermanentFailure(
        val reason: String,
    ) : SendResult

    public data object Unavailable : SendResult
}

/**
 * Common opaque raw-frame adapter contract implemented by Fake, BLE, Nostr, and future transports.
 */
public interface Transport {
    public val id: TransportId
    public val category: TransportCategory
    public val state: StateFlow<TransportState>
    public val isAvailable: StateFlow<Boolean>
    public val unavailabilityReason: StateFlow<TransportUnavailabilityReason>
    public val connectedPeers: StateFlow<Set<PeerId>>
    public val inboundFrames: SharedFlow<InboundFrame>

    public fun maxPayloadBytes(): Int

    public fun estimatedCost(): TransportCost

    public suspend fun start()

    public suspend fun stop()

    public suspend fun send(
        frame: ByteArray,
        peer: PeerId? = null,
    ): SendResult
}

public data class NostrSubscriptionConfig(
    val mode: InternetMode = InternetMode.OFF,
    val relayUrls: List<String> = emptyList(),
    val ownMailboxTags: Set<String> = emptySet(),
)

/**
 * Narrow control extension implemented by the Nostr internet transport adapter.
 */
public interface NostrTransportControl : Transport {
    public suspend fun configure(config: NostrSubscriptionConfig)

    public suspend fun sendAddressed(
        frame: ByteArray,
        recipientMailboxTag: String,
        relayExpirySec: Long,
    ): SendResult

    public suspend fun sendBridged(
        frame: ByteArray,
        relayExpirySec: Long,
    ): SendResult
}
