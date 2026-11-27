package com.omnimesh.core.store

import com.omnimesh.core.service.InternetMode
import com.omnimesh.core.service.MessageDirection
import com.omnimesh.core.service.TransportKind

/**
 * Immutable byte-sequence value type with value-based [equals]/[hashCode] and defensive copying.
 *
 * Draft contract (Phase 0 `A0.2`, aligned during `AB0.1`) — pending joint `AB0.2` freeze.
 */
public class Bytes private constructor(
    private val backing: ByteArray,
) {
    public val size: Int
        get() = backing.size

    public fun isEmpty(): Boolean = backing.isEmpty()

    public fun toByteArray(): ByteArray = backing.copyOf()

    public fun toHexLower(): String {
        val out = CharArray(backing.size * 2)
        for (i in backing.indices) {
            val v = backing[i].toInt() and BYTE_MASK
            out[i * 2] = HEX_CHARS[v ushr HIGH_NIBBLE_SHIFT]
            out[i * 2 + 1] = HEX_CHARS[v and LOW_NIBBLE_MASK]
        }
        return String(out)
    }

    override fun equals(other: Any?): Boolean = other is Bytes && backing.contentEquals(other.backing)

    override fun hashCode(): Int = backing.contentHashCode()

    override fun toString(): String = "Bytes(size=${backing.size})"

    public companion object {
        private const val BYTE_MASK = 0xFF
        private const val HIGH_NIBBLE_SHIFT = 4
        private const val LOW_NIBBLE_MASK = 0x0F
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        public fun copyOf(source: ByteArray): Bytes = Bytes(source.copyOf())

        public fun fromHex(hex: String): Bytes {
            require(hex.length % 2 == 0) { "Hex string must have even length" }
            val result = ByteArray(hex.length / 2)
            for (i in result.indices) {
                val hi = hexDigit(hex[i * 2])
                val lo = hexDigit(hex[i * 2 + 1])
                result[i] = ((hi shl HIGH_NIBBLE_SHIFT) or lo).toByte()
            }
            return Bytes(result)
        }

        private fun hexDigit(c: Char): Int =
            when (c) {
                in '0'..'9' -> c - '0'
                in 'a'..'f' -> c - 'a' + 10
                in 'A'..'F' -> c - 'A' + 10
                else -> throw IllegalArgumentException("Invalid hex character: $c")
            }
    }
}

public enum class StoredDeliveryStatus {
    QUEUED,
    SENT,
    SENT_UNCONFIRMED,
    DELIVERED_CONFIRMED,
    EXPIRED,
}

public enum class ContactTrustState {
    UNKNOWN_REQUEST,
    UNVERIFIED,
    VERIFIED,
    KEY_CHANGED,
    BLOCKED,
}

public data class MessageTimestamps(
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val savedAtMs: Long,
)

public data class StoredMessage(
    val msgId: Bytes,
    val conversationPeerEd25519Pk: Bytes,
    val direction: MessageDirection,
    val text: String,
    val replyToMsgIdHex: String? = null,
    val timestamps: MessageTimestamps,
    val deliveryStatus: StoredDeliveryStatus,
    val transportsUsed: Set<TransportKind>,
    val isRequest: Boolean = false,
    val isRead: Boolean = true,
)

public data class StoredWireFragment(
    val msgId: Bytes,
    val fragIndex: Int,
    val fragTotal: Int,
    val frameBytes: Bytes,
) {
    init {
        require(fragTotal >= 1) { "fragTotal must be >= 1" }
        require(fragIndex in 0 until fragTotal) { "fragIndex must be in 0 until fragTotal" }
        require(!frameBytes.isEmpty()) { "frameBytes must not be empty" }
    }
}

public data class QueueRetryState(
    val attemptCount: Int,
    val nextRetryAtMs: Long,
    val status: StoredDeliveryStatus,
) {
    init {
        require(attemptCount >= 0) { "attemptCount must be non-negative" }
    }
}

public data class QueueEntry(
    val msgId: Bytes,
    val msgType: Int,
    val recipientX25519Pk: Bytes?,
    val isRelayedThirdParty: Boolean,
    val sourcePeerHint: String?,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val relayExpirySec: Long,
    val retryState: QueueRetryState,
)

public data class PartialFrameHeader(
    val version: Int,
    val msgType: Int,
    val immutableFlags: Int,
    val fragTotal: Int,
    val totalEncryptedLen: Int,
    val relayExpirySec: Long,
)

public data class PartialAssemblyMeta(
    val msgId: Bytes,
    val header: PartialFrameHeader,
    val sourceNeighborKey: String,
    val firstSeenWallMs: Long,
    val timeoutAtWallMs: Long,
    val receivedBitmap: Int,
)

public sealed interface SeenLookupResult {
    public data object New : SeenLookupResult

    public data object Duplicate : SeenLookupResult

    public data object Conflict : SeenLookupResult
}

public data class StoredContact(
    val ed25519Pk: Bytes,
    val x25519Pk: Bytes,
    val keyId: Bytes,
    val displayName: String,
    val trustState: ContactTrustState,
    val fingerprint: String,
    val addedAtMs: Long,
    val verifiedAtMs: Long? = null,
    val previousKeyId: Bytes? = null,
)

public data class AppSettings(
    val internetMode: InternetMode = InternetMode.OFF,
    val internetDisclosureAccepted: Boolean = false,
    val bridgeOptInAccepted: Boolean = false,
    val autoOffAtEpochMillis: Long? = null,
    val nostrRelayUrls: List<String> = emptyList(),
    val localDisplayName: String? = null,
)
