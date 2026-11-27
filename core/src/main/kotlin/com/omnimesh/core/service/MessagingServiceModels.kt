package com.omnimesh.core.service

/**
 * Typed identifier for a contact record.
 * Exact canonical encoding (e.g., key-derived hex ID) will be frozen jointly in `AB0.2`.
 */
@JvmInline
public value class ContactId(
    public val value: String,
) {
    init {
        require(value.isNotBlank()) { "ContactId must not be blank" }
    }
}

/**
 * Typed identifier for a 128-bit random OmniMesh message ID.
 */
@JvmInline
public value class MessageId(
    public val value: String,
) {
    init {
        require(value.isNotBlank()) { "MessageId must not be blank" }
    }
}

/**
 * Local device identity metadata exposed to the UI for static QR display,
 * copy/paste contact exchange, and fingerprint verification.
 */
public data class IdentitySummary(
    val displayName: String,
    val ed25519PublicKeyHex: String,
    val x25519PublicKeyHex: String,
    val keyId: String,
    val fingerprint: String,
    val contactCardPayload: String,
)

/**
 * Verification trust state for a known contact.
 */
public enum class VerificationStatus {
    /** Contact added without out-of-band fingerprint comparison. */
    UNVERIFIED,

    /** Contact fingerprint has been explicitly compared and confirmed. */
    VERIFIED,

    /** Contact key changed relative to a previously stored key; UI must warn the user. */
    KEY_CHANGED,
}

/**
 * Relationship category controlling inbox placement and filtering.
 */
public enum class ContactRelation {
    /** Accepted contact shown in primary contacts and conversations. */
    CONTACT,

    /** Unknown sender placed in requests until accepted or blocked. */
    MESSAGE_REQUEST,

    /** Blocked sender; hidden from active inbox and blocked from sends. */
    BLOCKED,
}

/**
 * Contact snapshot rendered in Contacts, Message Requests, and Chat headers.
 */
public data class ContactRecord(
    val id: ContactId,
    val displayName: String,
    val ed25519PublicKeyHex: String,
    val x25519PublicKeyHex: String,
    val keyId: String,
    val fingerprint: String,
    val verificationStatus: VerificationStatus,
    val relation: ContactRelation,
    val previousKeyId: String? = null,
    val addedAtEpochMillis: Long,
    val verifiedAtEpochMillis: Long? = null,
)

/**
 * Transport types recognized by UI status banners and per-message history badges.
 */
public enum class TransportKind(
    public val isInternet: Boolean,
) {
    BLE(isInternet = false),
    INTERNET_NOSTR(isInternet = true),
    SNEAKERNET(isInternet = false),
    QR_OPTICAL(isInternet = false),
    WIFI(isInternet = false),
    AUDIO(isInternet = false),
    LORA(isInternet = false),
    RADIO_PUBLIC(isInternet = false),
    UNKNOWN(isInternet = false),
}

/**
 * Non-recoverable local rejection reasons for an outbound message.
 */
public enum class MessageFailureReason {
    MESSAGE_TOO_LARGE,
    CONTACT_BLOCKED,
    CRYPTO_ERROR,
    STORAGE_ERROR,
}

/**
 * Observable delivery lifecycle for a message.
 * Confirmed [Delivered] requires a verified recipient-signed, sender-encrypted delivery receipt.
 */
public sealed interface DeliveryState {
    /** Persisted locally in store-and-forward queue awaiting transmission. */
    public data object Queued : DeliveryState

    /**
     * Persisted locally while Internet Mode is off and no eligible local route is available.
     * UI renders "Waiting: internet mode is off" while keeping the message eligible for local peers.
     */
    public data object WaitingInternetOff : DeliveryState

    /** Sent onto a transport; waiting for a verified delivery receipt. */
    public data class Sent(
        val transport: TransportKind,
        val sentAtEpochMillis: Long,
    ) : DeliveryState

    /** Sent without a verified delivery receipt (e.g., one-way path or unacknowledged send). */
    public data class SentUnconfirmed(
        val transport: TransportKind,
        val sentAtEpochMillis: Long,
    ) : DeliveryState

    /** Confirmed only after verifying the recipient-signed encrypted receipt. */
    public data class Delivered(
        val transport: TransportKind,
        val deliveredAtEpochMillis: Long,
    ) : DeliveryState

    /** Message expiry elapsed before confirmed delivery. */
    public data class Expired(
        val expiredAtEpochMillis: Long,
    ) : DeliveryState

    /** Unrecoverable local send/validation failure. */
    public data class Failed(
        val reason: MessageFailureReason,
    ) : DeliveryState
}

/**
 * Direction of a chat message relative to the local device identity.
 */
public enum class MessageDirection {
    OUTBOUND,
    INBOUND,
}

/**
 * Observable chat message snapshot for conversation screens.
 */
public data class ChatMessage(
    val id: MessageId,
    val contactId: ContactId,
    val direction: MessageDirection,
    val body: String,
    val createdAtEpochMillis: Long,
    val expiresAtEpochMillis: Long,
    val deliveryState: DeliveryState,
    val transportsUsed: Set<TransportKind>,
    val isIncomingVerifiedSender: Boolean = false,
) {
    /**
     * True if this message traveled over an internet transport (outbound or inbound),
     * requiring the chat history internet icon even after Internet Mode is turned off.
     */
    public val hasInternetTransport: Boolean
        get() = transportsUsed.any { it.isInternet }
}

/**
 * Summary item for the primary conversation list.
 */
public data class ConversationSummary(
    val contact: ContactRecord,
    val lastMessagePreview: String?,
    val lastActivityEpochMillis: Long?,
    val unreadCount: Int,
    val pendingOutboundCount: Int,
) {
    init {
        require(unreadCount >= 0) { "unreadCount must be non-negative" }
        require(pendingOutboundCount >= 0) { "pendingOutboundCount must be non-negative" }
    }
}

/**
 * Operational availability state reported by each transport adapter.
 */
public enum class TransportAvailability {
    DISABLED,
    STARTING,
    ACTIVE,
    UNAVAILABLE,
    ERROR,
}

/**
 * Per-transport status entry for the always-visible banner and diagnostics view.
 */
public data class TransportStatus(
    val transport: TransportKind,
    val availability: TransportAvailability,
    val activePeerCount: Int = 0,
    val detail: String? = null,
) {
    init {
        require(activePeerCount >= 0) { "activePeerCount must be non-negative" }
    }
}

/**
 * Aggregate transport and queue status driving the top status banner and foreground notification.
 */
public data class MeshStatus(
    val transports: List<TransportStatus> = emptyList(),
    val blePeerCount: Int = 0,
    val connectedRelayCount: Int = 0,
    val queuedOutboundCount: Int = 0,
    val isForegroundServiceRequired: Boolean = false,
) {
    init {
        require(blePeerCount >= 0) { "blePeerCount must be non-negative" }
        require(connectedRelayCount >= 0) { "connectedRelayCount must be non-negative" }
        require(queuedOutboundCount >= 0) { "queuedOutboundCount must be non-negative" }
    }
}

/**
 * Global internet opt-in mode. Defaults to [OFF].
 */
public enum class InternetMode {
    /** Default: internet sockets/subscriptions stay closed; local transports only. */
    OFF,

    /** Sends own messages and receives messages addressed to local identity over internet. */
    OWN_MESSAGES,

    /** Explicit opt-in: also bridges other people's encrypted traffic under rate/size/battery caps. */
    BRIDGE,
}

/**
 * Global internet consent, bridge opt-in, and relay configuration state.
 * Drives the app-wide Material 3 red alert theme and persistent notification mode.
 */
public data class InternetConsentState(
    val mode: InternetMode = InternetMode.OFF,
    val hasAcknowledgedFirstUseDisclosure: Boolean = false,
    val hasAcknowledgedBridgeDisclosure: Boolean = false,
    val autoOffAtEpochMillis: Long? = null,
    val configuredRelays: List<String> = emptyList(),
    val isShuttingDown: Boolean = false,
) {
    /** True whenever the app must display the red Internet Mode alert theme and banner. */
    public val isInternetActive: Boolean
        get() = mode != InternetMode.OFF

    /** True whenever the banner must also indicate "BRIDGING for others". */
    public val isBridging: Boolean
        get() = mode == InternetMode.BRIDGE
}

/**
 * Progress state for the panic-wipe flow triggered after the 3-second cancellable countdown.
 */
public sealed interface WipeState {
    public data object Idle : WipeState

    public data object Wiping : WipeState

    public data object Completed : WipeState

    public data class Failed(
        val reason: String,
    ) : WipeState
}
